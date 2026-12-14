package br.car.dsp.service;

import br.car.dsp.config.download.DownloadThemeConfig;
import br.car.dsp.dto.DownloadFormatStatus;
import br.car.dsp.dto.DownloadItemResponse;
import br.car.dsp.dto.DownloadSearchRequest;
import br.car.dsp.dto.DownloadThemeResponse;
import br.car.dsp.repository.AreaOfInterestRepository;
import br.car.dsp.support.DownloadFileNameBuilder;
import br.car.dsp.support.FeaturesBundleZipBuilder;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Slf4j
@Service
@RequiredArgsConstructor
public class DownloadService {

	/** Formats the WFS can produce, and therefore the only ones with a fallback. */
	private static final Set<String> WFS_BACKED_FORMATS = Set.of("csv", "gpkg");

	private static final String GPKG_FORMAT = "gpkg";

	private final DownloadConfigService downloadConfigService;
	private final DownloadTerritoryFilterBuilder territoryFilterBuilder;
	private final GeoServerWfsClient geoServerWfsClient;
	private final DownloadFileNameBuilder downloadFileNameBuilder;
	private final AreaOfInterestRepository areaOfInterestRepository;
	private final FeaturesBundleZipBuilder featuresBundleZipBuilder;
	private final PreGeneratedGeoFileService preGeneratedGeoFileService;

	public List<DownloadThemeResponse> getThemes() {
		return downloadConfigService.getEnabledThemes().stream()
				.map(theme -> new DownloadThemeResponse(
						theme.code(),
						theme.name(),
						theme.formats(),
						theme.enabled()
				))
				.toList();
	}

	public List<DownloadItemResponse> search(DownloadSearchRequest request) {
		if (request == null || request.getLevel2() == null || request.getLevel2().isBlank()) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Level 2 is required to search downloads");
		}

		String level2 = request.getLevel2().trim();
		String level3 = blankToNull(request.getLevel3());
		territoryFilterBuilder.validateTerritory(level2, level3);

		List<DownloadThemeConfig> themes = downloadConfigService.getEnabledThemes();
		if (request.getTheme() != null && !request.getTheme().isBlank()) {
			themes = downloadConfigService.findEnabledTheme(request.getTheme())
					.map(List::of)
					.orElse(List.of());
		}

		String wfsBaseUrl = downloadConfigService.resolveWfsBaseUrl();
		List<DownloadItemResponse> items = new ArrayList<>();
		for (DownloadThemeConfig theme : themes) {
			Optional<PreGeneratedGeoFileService.PublishedGeoFile> published = firstFormat(theme)
					.flatMap(format -> preGeneratedGeoFileService.findPublished(
							level2, level3, theme.code(), format));
			boolean available;
			String lastUpdate;
			String lastFileGenerated;
			if (published.isPresent()) {
				available = true;
				lastUpdate = published.get().dataUpdatedAt();
				lastFileGenerated = published.get().generatedAt();
			} else {
				String cqlFilter = territoryFilterBuilder.buildCqlFilter(theme, level2, level3);
				String wfsTypeName = DownloadTerritoryFilterBuilder.wfsTypeName(theme, level3);
				long matched = geoServerWfsClient.countFeatures(wfsBaseUrl, wfsTypeName, cqlFilter);
				available = matched > 0;
				lastUpdate = null;
				if (available) {
					lastUpdate = geoServerWfsClient.fetchLatestAttributeValue(
							wfsBaseUrl,
							wfsTypeName,
							cqlFilter
					).orElse(null);
				}
				lastFileGenerated = null;
			}
			List<DownloadFormatStatus> formats = theme.formats().stream()
					.map(format -> new DownloadFormatStatus(
							format,
							available
									? DownloadFormatStatus.AVAILABLE
									: DownloadFormatStatus.UNAVAILABLE
					))
					.toList();
			items.add(new DownloadItemResponse(
					theme.code(),
					theme.name(),
					formats,
					lastUpdate,
					lastFileGenerated
			));
		}
		return items;
	}

	public ResponseEntity<Resource> downloadFile(String level2, String level3, String theme, String format) {
		if (level2 == null || level2.isBlank()) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Level 2 is required");
		}
		if (theme == null || theme.isBlank() || format == null || format.isBlank()) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Theme and format are required");
		}

		String normalizedLevel3 = blankToNull(level3);
		territoryFilterBuilder.validateTerritory(level2.trim(), normalizedLevel3);

		DownloadThemeConfig themeConfig = downloadConfigService.findEnabledTheme(theme)
				.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Theme not found"));

		String normalizedFormat = format.trim().toLowerCase(Locale.ROOT);
		if (!themeConfig.formats().contains(normalizedFormat)) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Format not supported for the theme");
		}

		String normalizedLevel2 = level2.trim();

		String wfsBaseUrl = downloadConfigService.resolveWfsBaseUrl();
		String cqlFilter = territoryFilterBuilder.buildCqlFilter(themeConfig, normalizedLevel2, normalizedLevel3);
		String wfsTypeName = DownloadTerritoryFilterBuilder.wfsTypeName(themeConfig, normalizedLevel3);
		long matched = geoServerWfsClient.countFeatures(wfsBaseUrl, wfsTypeName, cqlFilter);
		if (matched <= 0) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "File unavailable for download");
		}

		String fileName = downloadFileNameBuilder.build(
				normalizedLevel2,
				normalizedLevel3,
				themeConfig.name(),
				normalizedFormat
		);
		// S3-first: stream the object the job already wrote. The response starts only after the
		// object opens, so a missing file can still fall back to the WFS. That fallback also
		// streams, and the response starts only after the WFS body is open.
		Optional<PreGeneratedGeoFileService.OpenedGeoFile> preGenerated = preGeneratedGeoFileService.open(
				normalizedLevel2,
				normalizedLevel3,
				themeConfig.code(),
				normalizedFormat
		);
		if (preGenerated.isPresent()) {
			PreGeneratedGeoFileService.OpenedGeoFile object = preGenerated.get();
			log.info(
					"Download served from S3 | level2={} level3={} theme={} format={} bytes={}",
					normalizedLevel2,
					normalizedLevel3,
					themeConfig.code(),
					normalizedFormat,
					object.contentLength()
			);
			return attachment(new StreamedGeoFileResource(object.body(), object.contentLength()), fileName);
		}

		GeoServerWfsClient.OpenedWfsDownload content = openFromWfs(
				themeConfig, normalizedLevel2, normalizedLevel3, normalizedFormat);
		log.info(
				"Download served from WFS | level2={} level3={} theme={} format={} bytes={}",
				normalizedLevel2,
				normalizedLevel3,
				themeConfig.code(),
				normalizedFormat,
				content.contentLength()
		);
		return attachment(new StreamedGeoFileResource(content.body(), content.contentLength()), fileName);
	}

	private static ResponseEntity<Resource> attachment(Resource body, String fileName) {
		HttpHeaders headers = new HttpHeaders();
		headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
		headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + fileName + "\"");
		long contentLength = contentLength(body);
		if (contentLength >= 0) {
			headers.setContentLength(contentLength);
		}
		return new ResponseEntity<>(body, headers, HttpStatus.OK);
	}

	private static long contentLength(Resource body) {
		try {
			return body.contentLength();
		} catch (IOException ex) {
			return -1L;
		}
	}

	/** S3 body copied to the response as it arrives. Length comes from the object, not from reading it. */
	private static final class StreamedGeoFileResource extends InputStreamResource {

		private final long contentLength;

		private StreamedGeoFileResource(InputStream body, long contentLength) {
			super(body);
			this.contentLength = contentLength;
		}

		@Override
		public long contentLength() {
			return contentLength;
		}
	}

	/**
	 * Fallback for what the object storage does not have. {@code csv} and {@code gpkg} exist in
	 * the WFS; any other format is served exclusively from the pre-generated file.
	 */
	private GeoServerWfsClient.OpenedWfsDownload openFromWfs(DownloadThemeConfig themeConfig, String level2,
			String level3, String format) {
		if (!WFS_BACKED_FORMATS.contains(format)) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "File unavailable for download");
		}

		String wfsBaseUrl = downloadConfigService.resolveWfsBaseUrl();
		String cqlFilter = territoryFilterBuilder.buildCqlFilter(themeConfig, level2, level3);
		String wfsTypeName = DownloadTerritoryFilterBuilder.wfsTypeName(themeConfig, level3);
		if (isGpkg(format)) {
			return geoServerWfsClient.openGpkg(wfsBaseUrl, wfsTypeName, cqlFilter);
		}
		return geoServerWfsClient.openCsv(wfsBaseUrl, wfsTypeName, cqlFilter);
	}

	/**
	 * First format of the theme: one HeadObject answers availability, {@code lastFileGenerated}
	 * and {@code lastUpdate}.
	 *
	 * <p>{@code rer-dsp-job-geo-file-generation} publishes every format of a theme/territory in the
	 * same run, so their metadata is always the same — checking one format is equivalent to
	 * checking all of them, without the extra HeadObject calls.
	 */
	private static Optional<String> firstFormat(DownloadThemeConfig theme) {
		List<String> formats = theme.formats();
		return formats == null || formats.isEmpty()
				? Optional.empty()
				: Optional.of(formats.getFirst());
	}

	public ResponseEntity<byte[]> downloadFeaturesBundle(String aoiId, String format) {
		String normalizedAoiId = blankToNull(aoiId);
		if (normalizedAoiId == null) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Area of interest id is required");
		}
		String normalizedFormat = normalizeBundleFormat(format);
		if (!areaOfInterestRepository.existsById(normalizedAoiId)) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Area of interest not found");
		}

		String wfsBaseUrl = downloadConfigService.resolveWfsBaseUrl();
		Map<String, byte[]> entries = new LinkedHashMap<>();

		for (DownloadThemeConfig theme : downloadConfigService.getEnabledThemes()) {
			List<String> bundleFormats = bundleFormats(theme).stream()
					.filter(candidate -> isFormat(candidate, normalizedFormat))
					.toList();
			if (bundleFormats.isEmpty()) {
				continue;
			}

			String cqlFilter = territoryFilterBuilder.buildAoiScopedCqlFilter(theme, normalizedAoiId);
			long matched = geoServerWfsClient.countFeatures(wfsBaseUrl, theme.typeName(), cqlFilter);
			if (matched <= 0) {
				continue;
			}

			for (String entryFormat : bundleFormats) {
				byte[] content = isGpkg(entryFormat)
						? geoServerWfsClient.downloadGpkg(wfsBaseUrl, theme.typeName(), cqlFilter)
						: geoServerWfsClient.downloadCsv(wfsBaseUrl, theme.typeName(), cqlFilter);
				String entryName = downloadFileNameBuilder.buildForAoi(
						normalizedAoiId, theme.name(), entryFormat);
				entries.put(entryName, content);
			}
		}

		if (entries.isEmpty()) {
			throw new ResponseStatusException(
					HttpStatus.NOT_FOUND,
					"No downloadable features for the selected area of interest"
			);
		}

		byte[] zipBytes;
		try {
			zipBytes = featuresBundleZipBuilder.build(entries);
		} catch (IOException ex) {
			throw new ResponseStatusException(
					HttpStatus.INTERNAL_SERVER_ERROR,
					"Failed to build features bundle",
					ex
			);
		}

		String fileName = downloadFileNameBuilder.buildBundleArchiveName(normalizedAoiId);
		HttpHeaders headers = new HttpHeaders();
		headers.setContentType(MediaType.parseMediaType("application/zip"));
		headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + fileName + "\"");
		headers.setContentLength(zipBytes.length);

		return new ResponseEntity<>(zipBytes, headers, HttpStatus.OK);
	}

	private static String normalizeBundleFormat(String format) {
		if (format == null || format.isBlank()) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Format is required");
		}
		String normalized = format.trim().toLowerCase(Locale.ROOT);
		if (!WFS_BACKED_FORMATS.contains(normalized)) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Format not supported");
		}
		return normalized;
	}

	/** CSV and GeoPackage are the formats an area-of-interest bundle can carry. */
	private static List<String> bundleFormats(DownloadThemeConfig theme) {
		if (theme.formats() == null) {
			return List.of();
		}
		return theme.formats().stream()
				.filter(format -> isFormat(format, "csv") || isGpkg(format))
				.toList();
	}

	private static boolean isGpkg(String format) {
		return isFormat(format, GPKG_FORMAT);
	}

	private static boolean isFormat(String format, String expected) {
		return format != null && expected.equalsIgnoreCase(format.trim());
	}

	private static String blankToNull(String value) {
		if (value == null || value.isBlank()) {
			return null;
		}
		return value.trim();
	}
}
