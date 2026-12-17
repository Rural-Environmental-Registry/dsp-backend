package br.car.dsp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

@Slf4j
@Service
public class GeoServerWfsClient {

	public static final String LAST_UPDATE_ATTRIBUTE = "updated_at";

	private final ObjectMapper objectMapper;
	private final RestClient restClient;
	private final HttpClient httpClient;

	@Autowired
	public GeoServerWfsClient(ObjectMapper objectMapper) {
		this(objectMapper, RestClient.create(), HttpClient.newHttpClient());
	}

	GeoServerWfsClient(ObjectMapper objectMapper, RestClient restClient) {
		this(objectMapper, restClient, HttpClient.newHttpClient());
	}

	GeoServerWfsClient(ObjectMapper objectMapper, RestClient restClient, HttpClient httpClient) {
		this.objectMapper = objectMapper;
		this.restClient = restClient;
		this.httpClient = httpClient;
	}

	/**
	 * Open WFS body. The caller closes {@link OpenedWfsDownload#body()}.
	 * Content length is {@code -1} when GeoServer omits it.
	 */
	public record OpenedWfsDownload(InputStream body, long contentLength) implements AutoCloseable {
		@Override
		public void close() throws IOException {
			body.close();
		}
	}

	public long countFeatures(String wfsBaseUrl, String typeName, String cqlFilter) {
		if ("1=0".equals(cqlFilter)) {
			return 0L;
		}
		String url = buildGetFeatureUrl(
				wfsBaseUrl,
				typeName,
				null,
				cqlFilter,
				true
		);
		try {
			String body = restClient.get()
					.uri(URI.create(url))
					.retrieve()
					.body(String.class);
			if (body == null || body.isBlank()) {
				return 0L;
			}
			if (body.trim().startsWith("<")) {
				return parseNumberMatchedFromXml(body);
			}
			JsonNode root = objectMapper.readTree(body);
			if (root.hasNonNull("numberMatched")) {
				return root.get("numberMatched").asLong(0L);
			}
			if (root.has("features") && root.get("features").isArray()) {
				return root.get("features").size();
			}
			return 0L;
		} catch (Exception ex) {
			log.warn("WFS count failed for {}: {}", typeName, ex.getMessage());
			return 0L;
		}
	}

	public OpenedWfsDownload openCsv(String wfsBaseUrl, String typeName, String cqlFilter) {
		return open(wfsBaseUrl, typeName, cqlFilter, "csv");
	}

	public OpenedWfsDownload openGpkg(String wfsBaseUrl, String typeName, String cqlFilter) {
		return open(wfsBaseUrl, typeName, cqlFilter, "gpkg");
	}

	public byte[] downloadCsv(String wfsBaseUrl, String typeName, String cqlFilter) {
		return readAll(openCsv(wfsBaseUrl, typeName, cqlFilter), typeName);
	}

	public byte[] downloadGpkg(String wfsBaseUrl, String typeName, String cqlFilter) {
		return readAll(openGpkg(wfsBaseUrl, typeName, cqlFilter), typeName);
	}

	private OpenedWfsDownload open(String wfsBaseUrl, String typeName, String cqlFilter, String outputFormat) {
		String url = buildGetFeatureUrl(wfsBaseUrl, typeName, outputFormat, cqlFilter, false);
		HttpRequest request = HttpRequest.newBuilder(URI.create(url)).GET().build();
		HttpResponse<InputStream> response;
		try {
			response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw gatewayFailure(typeName, ex);
		} catch (Exception ex) {
			throw gatewayFailure(typeName, ex);
		}
		int status = response.statusCode();
		if (status < 200 || status >= 300) {
			closeQuietly(response.body());
			throw gatewayFailure(typeName, new IOException("WFS status " + status));
		}
		long contentLength = response.headers().firstValueAsLong("Content-Length").orElse(-1L);
		PushbackInputStream body = new PushbackInputStream(response.body());
		try {
			int first = body.read();
			if (first < 0) {
				closeQuietly(body);
				throw new ResponseStatusException(HttpStatus.NOT_FOUND, "File unavailable for download");
			}
			body.unread(first);
		} catch (ResponseStatusException ex) {
			throw ex;
		} catch (IOException ex) {
			closeQuietly(body);
			throw gatewayFailure(typeName, ex);
		}
		return new OpenedWfsDownload(body, contentLength);
	}

	private byte[] readAll(OpenedWfsDownload opened, String typeName) {
		try (OpenedWfsDownload download = opened) {
			return download.body().readAllBytes();
		} catch (ResponseStatusException ex) {
			throw ex;
		} catch (IOException ex) {
			throw gatewayFailure(typeName, ex);
		}
	}

	private static ResponseStatusException gatewayFailure(String typeName, Exception ex) {
		log.error("WFS download failed for {}", typeName, ex);
		return new ResponseStatusException(
				HttpStatus.BAD_GATEWAY,
				"Failed to query GeoServer for download",
				ex
		);
	}

	private static void closeQuietly(InputStream body) {
		if (body == null) {
			return;
		}
		try {
			body.close();
		} catch (IOException ignored) {
			// The caller already has the failure that matters.
		}
	}

	public Optional<String> fetchLatestAttributeValue(String wfsBaseUrl, String typeName, String cqlFilter) {
		if ("1=0".equals(cqlFilter)) {
			return Optional.empty();
		}
		String url = buildLatestAttributeValueUrl(wfsBaseUrl, typeName, cqlFilter);
		try {
			String body = restClient.get()
					.uri(URI.create(url))
					.retrieve()
					.body(String.class);
			if (body == null || body.isBlank()) {
				return Optional.empty();
			}
			JsonNode root = objectMapper.readTree(body);
			JsonNode features = root.get("features");
			if (features == null || !features.isArray() || features.isEmpty()) {
				return Optional.empty();
			}
			JsonNode attribute = features.get(0).path("properties").path(LAST_UPDATE_ATTRIBUTE);
			if (attribute.isMissingNode() || attribute.isNull()) {
				return Optional.empty();
			}
			return Optional.of(attribute.asText());
		} catch (Exception ex) {
			log.warn("WFS last update fetch failed for {}: {}", typeName, ex.getMessage());
			return Optional.empty();
		}
	}

	private static String buildGetFeatureUrl(
			String wfsBaseUrl,
			String typeName,
			String outputFormat,
			String cqlFilter,
			boolean hitsOnly
	) {
		StringBuilder url = new StringBuilder(wfsBaseUrl.replaceAll("/$", ""));
		url.append("?service=WFS");
		url.append("&version=2.0.0");
		url.append("&request=GetFeature");
		url.append("&typeNames=").append(encode(typeName));
		if (outputFormat != null && !outputFormat.isBlank()) {
			url.append("&outputFormat=").append(encode(outputFormat));
		}
		url.append("&srsName=EPSG:4326");
		if (hitsOnly) {
			url.append("&resultType=hits");
		}
		if (cqlFilter != null && !cqlFilter.isBlank()) {
			url.append("&CQL_FILTER=").append(encode(cqlFilter));
		}
		return url.toString();
	}

	static String buildLatestAttributeValueUrl(String wfsBaseUrl, String typeName, String cqlFilter) {
		StringBuilder url = new StringBuilder(wfsBaseUrl.replaceAll("/$", ""));
		url.append("?service=WFS");
		url.append("&version=2.0.0");
		url.append("&request=GetFeature");
		url.append("&typeNames=").append(encode(typeName));
		url.append("&outputFormat=").append(encode("application/json"));
		url.append("&propertyName=").append(encode(LAST_UPDATE_ATTRIBUTE));
		url.append("&sortBy=").append(encode(LAST_UPDATE_ATTRIBUTE + " D"));
		url.append("&count=1");
		url.append("&srsName=EPSG:4326");
		if (cqlFilter != null && !cqlFilter.isBlank()) {
			url.append("&CQL_FILTER=").append(encode(cqlFilter));
		}
		return url.toString();
	}

	private static long parseNumberMatchedFromXml(String body) {
		int index = body.indexOf("numberMatched=\"");
		if (index < 0) {
			return 0L;
		}
		int start = index + "numberMatched=\"".length();
		int end = body.indexOf('"', start);
		if (end < 0) {
			return 0L;
		}
		try {
			return Long.parseLong(body.substring(start, end));
		} catch (NumberFormatException ex) {
			return 0L;
		}
	}

	private static String encode(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8);
	}
}
