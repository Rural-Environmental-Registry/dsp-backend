package br.car.dsp.service;

import br.car.dsp.config.download.DownloadTerritoryFilterConfig;
import br.car.dsp.config.download.DownloadThemeConfig;
import br.car.dsp.dto.DownloadFormatStatus;
import br.car.dsp.dto.DownloadItemResponse;
import br.car.dsp.dto.DownloadSearchRequest;
import br.car.dsp.dto.DownloadThemeResponse;
import br.car.dsp.support.DownloadFileNameBuilder;
import br.car.dsp.support.FeaturesBundleZipBuilder;
import br.car.dsp.repository.AreaOfInterestRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DownloadServiceTest {

	@Mock
	private DownloadConfigService downloadConfigService;

	@Mock
	private DownloadTerritoryFilterBuilder territoryFilterBuilder;

	@Mock
	private GeoServerWfsClient geoServerWfsClient;

	@Mock
	private DownloadFileNameBuilder downloadFileNameBuilder;

	@Mock
	private AreaOfInterestRepository areaOfInterestRepository;

	@Mock
	private FeaturesBundleZipBuilder featuresBundleZipBuilder;

	@Mock
	private PreGeneratedGeoFileService preGeneratedGeoFileService;

	@InjectMocks
	private DownloadService downloadService;

	private DownloadThemeConfig areaTheme;
	private DownloadThemeConfig linkedTheme;

	@BeforeEach
	void setUp() {
		lenient().when(preGeneratedGeoFileService.open(anyString(), any(), anyString(), anyString()))
				.thenReturn(java.util.Optional.empty());
		lenient().when(preGeneratedGeoFileService.findPublished(anyString(), any(), anyString(), anyString()))
				.thenReturn(java.util.Optional.empty());
		areaTheme = new DownloadThemeConfig(
				"area_of_interest",
				"Area of interest",
				"dsp:area-of-interest",
				List.of("csv", "gpkg"),
				true,
				new DownloadTerritoryFilterConfig("direct", "territory_level_3_id", null)
		);
		linkedTheme = new DownloadThemeConfig(
				"generic_layer",
				"Generic layer",
				"dsp:generic-layer",
				List.of("csv"),
				true,
				new DownloadTerritoryFilterConfig("aoi_linked", null, "area_of_interest_id")
		);
	}

	@Test
	void getThemes_ShouldReturnEnabledThemesFromConfig() {
		when(downloadConfigService.getEnabledThemes()).thenReturn(List.of(areaTheme));

		List<DownloadThemeResponse> themes = downloadService.getThemes();

		assertEquals(1, themes.size());
		assertEquals("area_of_interest", themes.getFirst().code());
		assertEquals("Area of interest", themes.getFirst().name());
	}

	@Test
	void search_ShouldRequireLevel2() {
		DownloadSearchRequest request = new DownloadSearchRequest();

		ResponseStatusException exception = assertThrows(
				ResponseStatusException.class,
				() -> downloadService.search(request)
		);

		assertEquals(HttpStatus.BAD_REQUEST, exception.getStatusCode());
	}

	@Test
	void search_ShouldReturnAvailableFormatsWhenWfsHasFeatures() {
		DownloadSearchRequest request = new DownloadSearchRequest();
		request.setLevel2("DF");

		when(downloadConfigService.getEnabledThemes()).thenReturn(List.of(areaTheme));
		when(downloadConfigService.resolveWfsBaseUrl()).thenReturn("http://localhost:22669/geoserver/dsp/wfs");
		when(territoryFilterBuilder.buildCqlFilter(areaTheme, "DF", null))
				.thenReturn("territory_level_3_id IN ('5300108')");
		when(geoServerWfsClient.countFeatures(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(2L);
		when(geoServerWfsClient.fetchLatestAttributeValue(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(java.util.Optional.of("2024-06-15T10:30:00Z"));

		List<DownloadItemResponse> items = downloadService.search(request);

		assertEquals(1, items.size());
		assertEquals("area_of_interest", items.getFirst().themeCode());
		assertEquals("2024-06-15T10:30:00Z", items.getFirst().lastUpdate());
		assertNull(items.getFirst().lastFileGenerated());
		assertTrue(items.getFirst().formats().stream().anyMatch(format ->
				"csv".equals(format.format()) && DownloadFormatStatus.AVAILABLE.equals(format.status())));
		verify(territoryFilterBuilder).validateTerritory("DF", null);
	}

	@Test
	void search_ShouldSkipLastUpdateFetchWhenNoFeaturesMatched() {
		DownloadSearchRequest request = new DownloadSearchRequest();
		request.setLevel2("DF");

		when(downloadConfigService.getEnabledThemes()).thenReturn(List.of(areaTheme));
		when(downloadConfigService.resolveWfsBaseUrl()).thenReturn("http://localhost:22669/geoserver/dsp/wfs");
		when(territoryFilterBuilder.buildCqlFilter(areaTheme, "DF", null))
				.thenReturn("territory_level_3_id IN ('5300108')");
		when(geoServerWfsClient.countFeatures(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(0L);

		List<DownloadItemResponse> items = downloadService.search(request);

		assertEquals(1, items.size());
		assertNull(items.getFirst().lastUpdate());
		assertNull(items.getFirst().lastFileGenerated());
		verify(geoServerWfsClient, never()).fetchLatestAttributeValue(anyString(), anyString(), anyString());
	}

	@Test
	void search_ShouldKeepAvailableWhenLastUpdateFetchFails() {
		DownloadSearchRequest request = new DownloadSearchRequest();
		request.setLevel2("DF");

		when(downloadConfigService.getEnabledThemes()).thenReturn(List.of(areaTheme));
		when(downloadConfigService.resolveWfsBaseUrl()).thenReturn("http://localhost:22669/geoserver/dsp/wfs");
		when(territoryFilterBuilder.buildCqlFilter(areaTheme, "DF", null))
				.thenReturn("territory_level_3_id IN ('5300108')");
		when(geoServerWfsClient.countFeatures(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(1L);
		when(geoServerWfsClient.fetchLatestAttributeValue(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(java.util.Optional.empty());

		List<DownloadItemResponse> items = downloadService.search(request);

		assertEquals(1, items.size());
		assertNull(items.getFirst().lastUpdate());
		assertTrue(items.getFirst().formats().stream().anyMatch(format ->
				DownloadFormatStatus.AVAILABLE.equals(format.status())));
	}

	@Test
	void search_ShouldFilterByTheme() {
		DownloadSearchRequest request = new DownloadSearchRequest();
		request.setLevel2("DF");
		request.setTheme("area_of_interest");

		when(downloadConfigService.findEnabledTheme("area_of_interest")).thenReturn(java.util.Optional.of(areaTheme));
		when(downloadConfigService.resolveWfsBaseUrl()).thenReturn("http://localhost:22669/geoserver/dsp/wfs");
		when(territoryFilterBuilder.buildCqlFilter(areaTheme, "DF", null))
				.thenReturn("territory_level_3_id IN ('5300108')");
		when(geoServerWfsClient.countFeatures(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(0L);

		List<DownloadItemResponse> items = downloadService.search(request);

		assertEquals(1, items.size());
		assertTrue(items.getFirst().formats().stream().allMatch(format ->
				DownloadFormatStatus.UNAVAILABLE.equals(format.status())));
	}

	@Test
	void downloadFile_ShouldReturnCsvBytesWhenAvailable() {
		when(downloadConfigService.findEnabledTheme("area_of_interest")).thenReturn(java.util.Optional.of(areaTheme));
		when(downloadConfigService.resolveWfsBaseUrl()).thenReturn("http://localhost:22669/geoserver/dsp/wfs");
		when(territoryFilterBuilder.buildCqlFilter(areaTheme, "DF", null))
				.thenReturn("territory_level_3_id IN ('5300108')");
		when(geoServerWfsClient.countFeatures(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(1L);
		when(geoServerWfsClient.openCsv(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(wfsBody("id,name\n1,test\n".getBytes()));
		when(downloadFileNameBuilder.build("DF", null, "Area of interest", "csv"))
				.thenReturn("area-of-interest_df.csv");

		ResponseEntity<Resource> response = downloadService.downloadFile("DF", null, "area_of_interest", "csv");

		assertEquals(HttpStatus.OK, response.getStatusCode());
		assertTrue(bodyBytes(response).length > 0);
		assertTrue(response.getHeaders().getFirst("Content-Disposition")
				.contains("area-of-interest_df.csv"));
	}

	@Test
	void downloadFile_ShouldReturnNotFoundWhenUnavailable() {
		when(downloadConfigService.findEnabledTheme("area_of_interest")).thenReturn(java.util.Optional.of(areaTheme));
		when(downloadConfigService.resolveWfsBaseUrl()).thenReturn("http://localhost:22669/geoserver/dsp/wfs");
		when(territoryFilterBuilder.buildCqlFilter(areaTheme, "DF", null))
				.thenReturn("territory_level_3_id IN ('')");
		when(geoServerWfsClient.countFeatures(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(0L);

		ResponseStatusException exception = assertThrows(
				ResponseStatusException.class,
				() -> downloadService.downloadFile("DF", null, "area_of_interest", "csv")
		);

		assertEquals(HttpStatus.NOT_FOUND, exception.getStatusCode());
	}

	@Test
	void downloadFile_ShouldServePreGeneratedFileWithoutTouchingTheWfs() {
		when(downloadConfigService.findEnabledTheme("area_of_interest")).thenReturn(java.util.Optional.of(areaTheme));
		when(downloadConfigService.resolveWfsBaseUrl()).thenReturn("http://localhost:22669/geoserver/dsp/wfs");
		when(territoryFilterBuilder.buildCqlFilter(areaTheme, "DF", null))
				.thenReturn("territory_level_3_id IN ('5300108')");
		when(geoServerWfsClient.countFeatures(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(1L);
		byte[] published = "id,name\n1,pre-generated\n".getBytes();
		when(preGeneratedGeoFileService.open("DF", null, "area_of_interest", "csv"))
				.thenReturn(java.util.Optional.of(new PreGeneratedGeoFileService.OpenedGeoFile(
						new ByteArrayInputStream(published), published.length)));
		when(downloadFileNameBuilder.build("DF", null, "Area of interest", "csv"))
				.thenReturn("area-of-interest_df.csv");

		ResponseEntity<Resource> response = downloadService.downloadFile("DF", null, "area_of_interest", "csv");

		assertEquals(HttpStatus.OK, response.getStatusCode());
		assertEquals("id,name\n1,pre-generated\n", new String(bodyBytes(response)));
		assertEquals(published.length, response.getHeaders().getContentLength());
		verify(geoServerWfsClient, never()).openCsv(anyString(), anyString(), anyString());
		verify(geoServerWfsClient).countFeatures(anyString(), eq("dsp:area-of-interest"), anyString());
	}

	@Test
	void downloadFile_ShouldQueryTheLevel3ViewForAnAoiLinkedTheme() {
		when(downloadConfigService.findEnabledTheme("generic_layer")).thenReturn(java.util.Optional.of(linkedTheme));
		when(downloadConfigService.resolveWfsBaseUrl()).thenReturn("http://localhost:22669/geoserver/dsp/wfs");
		when(territoryFilterBuilder.buildCqlFilter(linkedTheme, "AM", "1302603"))
				.thenReturn("territory_level_3_id = '1302603'");
		when(geoServerWfsClient.countFeatures(anyString(), eq("dsp:v_generic_layer_l3"), anyString()))
				.thenReturn(1L);
		when(geoServerWfsClient.openCsv(anyString(), eq("dsp:v_generic_layer_l3"), anyString()))
				.thenReturn(wfsBody("id\n1\n".getBytes()));
		when(downloadFileNameBuilder.build("AM", "1302603", "Generic layer", "csv"))
				.thenReturn("generic-layer_am_1302603.csv");

		ResponseEntity<Resource> response = downloadService.downloadFile(
				"AM", "1302603", "generic_layer", "csv");

		assertEquals("id\n1\n", new String(bodyBytes(response)));
		verify(geoServerWfsClient, never()).openCsv(anyString(), eq("dsp:generic-layer"), anyString());
	}

	@Test
	void downloadFile_ShouldFallBackToTheWfsWhenTheFileIsNotPublishedYet() {
		when(downloadConfigService.findEnabledTheme("area_of_interest")).thenReturn(java.util.Optional.of(areaTheme));
		when(preGeneratedGeoFileService.open("DF", null, "area_of_interest", "csv"))
				.thenReturn(java.util.Optional.empty());
		when(downloadConfigService.resolveWfsBaseUrl()).thenReturn("http://localhost:22669/geoserver/dsp/wfs");
		when(territoryFilterBuilder.buildCqlFilter(areaTheme, "DF", null))
				.thenReturn("territory_level_3_id IN ('5300108')");
		when(geoServerWfsClient.countFeatures(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(1L);
		when(geoServerWfsClient.openCsv(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(wfsBody("id,name\n1,from-wfs\n".getBytes()));
		when(downloadFileNameBuilder.build("DF", null, "Area of interest", "csv"))
				.thenReturn("area-of-interest_df.csv");

		ResponseEntity<Resource> response = downloadService.downloadFile("DF", null, "area_of_interest", "csv");

		assertEquals("id,name\n1,from-wfs\n", new String(bodyBytes(response)));
	}

	@Test
	void downloadFile_ShouldFallBackToWfsGpkgWhenTheObjectIsMissing() {
		when(downloadConfigService.findEnabledTheme("area_of_interest")).thenReturn(java.util.Optional.of(areaTheme));
		when(preGeneratedGeoFileService.open("DF", null, "area_of_interest", "gpkg"))
				.thenReturn(java.util.Optional.empty());
		when(downloadConfigService.resolveWfsBaseUrl()).thenReturn("http://localhost:22669/geoserver/dsp/wfs");
		when(territoryFilterBuilder.buildCqlFilter(areaTheme, "DF", null))
				.thenReturn("territory_level_3_id IN ('5300108')");
		when(geoServerWfsClient.countFeatures(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(1L);
		when(geoServerWfsClient.openGpkg(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(wfsBody(new byte[] { 1, 2, 3 }));
		when(downloadFileNameBuilder.build("DF", null, "Area of interest", "gpkg"))
				.thenReturn("area-of-interest_df.gpkg");

		ResponseEntity<Resource> response = downloadService.downloadFile("DF", null, "area_of_interest", "gpkg");

		assertEquals(HttpStatus.OK, response.getStatusCode());
		assertArrayEquals(new byte[] { 1, 2, 3 }, bodyBytes(response));
		assertTrue(response.getHeaders().getFirst("Content-Disposition").contains("area-of-interest_df.gpkg"));
		verify(geoServerWfsClient, never()).openCsv(anyString(), anyString(), anyString());
	}

	@Test
	void downloadFile_ShouldReturnNotFoundForGpkgWhenTheCutHasNoFeatures() {
		when(downloadConfigService.findEnabledTheme("area_of_interest")).thenReturn(java.util.Optional.of(areaTheme));
		when(downloadConfigService.resolveWfsBaseUrl()).thenReturn("http://localhost:22669/geoserver/dsp/wfs");
		when(territoryFilterBuilder.buildCqlFilter(areaTheme, "DF", null))
				.thenReturn("territory_level_3_id IN ('')");
		when(geoServerWfsClient.countFeatures(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(0L);

		ResponseStatusException exception = assertThrows(
				ResponseStatusException.class,
				() -> downloadService.downloadFile("DF", null, "area_of_interest", "gpkg")
		);

		assertEquals(HttpStatus.NOT_FOUND, exception.getStatusCode());
		verify(geoServerWfsClient, never()).openGpkg(anyString(), anyString(), anyString());
	}

	@Test
	void search_ShouldListGpkgAvailableWhenWfsHasFeaturesEvenWithoutBucketObject() {
		DownloadSearchRequest request = new DownloadSearchRequest();
		request.setLevel2("DF");
		when(downloadConfigService.getEnabledThemes()).thenReturn(List.of(areaTheme));
		when(downloadConfigService.resolveWfsBaseUrl()).thenReturn("http://localhost:22669/geoserver/dsp/wfs");
		when(territoryFilterBuilder.buildCqlFilter(areaTheme, "DF", null))
				.thenReturn("territory_level_3_id IN ('5300108')");
		when(geoServerWfsClient.countFeatures(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(2L);

		List<DownloadItemResponse> items = downloadService.search(request);

		assertTrue(items.getFirst().formats().stream().anyMatch(format ->
				"gpkg".equals(format.format()) && DownloadFormatStatus.AVAILABLE.equals(format.status())));
		assertTrue(items.getFirst().formats().stream().anyMatch(format ->
				"csv".equals(format.format()) && DownloadFormatStatus.AVAILABLE.equals(format.status())));
	}

	@Test
	void search_ShouldListFormatsUnavailableWhenTheCutIsEmptyEvenIfGpkgIsInTheBucket() {
		DownloadSearchRequest request = new DownloadSearchRequest();
		request.setLevel2("DF");
		when(downloadConfigService.getEnabledThemes()).thenReturn(List.of(areaTheme));
		when(downloadConfigService.resolveWfsBaseUrl()).thenReturn("http://localhost:22669/geoserver/dsp/wfs");
		when(territoryFilterBuilder.buildCqlFilter(areaTheme, "DF", null))
				.thenReturn("territory_level_3_id IN ('')");
		when(geoServerWfsClient.countFeatures(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(0L);

		List<DownloadItemResponse> items = downloadService.search(request);

		assertTrue(items.getFirst().formats().stream().allMatch(format ->
				DownloadFormatStatus.UNAVAILABLE.equals(format.status())));
		assertNull(items.getFirst().lastFileGenerated());
	}

	@Test
	void downloadFile_ShouldReturnNotFoundWhenPreGeneratedExistsButTheCutIsEmpty() {
		when(downloadConfigService.findEnabledTheme("area_of_interest")).thenReturn(java.util.Optional.of(areaTheme));
		when(downloadConfigService.resolveWfsBaseUrl()).thenReturn("http://localhost:22669/geoserver/dsp/wfs");
		when(territoryFilterBuilder.buildCqlFilter(areaTheme, "DF", null))
				.thenReturn("territory_level_3_id IN ('')");
		when(geoServerWfsClient.countFeatures(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(0L);

		ResponseStatusException exception = assertThrows(
				ResponseStatusException.class,
				() -> downloadService.downloadFile("DF", null, "area_of_interest", "gpkg")
		);

		assertEquals(HttpStatus.NOT_FOUND, exception.getStatusCode());
	}

	@Test
	void search_ShouldReadAvailabilityAndDatesFromTheObjectWhenItExists() {
		DownloadSearchRequest request = new DownloadSearchRequest();
		request.setLevel2("DF");
		request.setLevel3("5300108");

		when(downloadConfigService.getEnabledThemes()).thenReturn(List.of(areaTheme));
		when(preGeneratedGeoFileService.findPublished("DF", "5300108", "area_of_interest", "csv"))
				.thenReturn(java.util.Optional.of(new PreGeneratedGeoFileService.PublishedGeoFile(
						"2026-03-04T10:00:00Z",
						"2026-09-01T12:00:00Z")));

		List<DownloadItemResponse> items = downloadService.search(request);

		assertEquals("2026-09-01T12:00:00Z", items.getFirst().lastUpdate());
		assertEquals("2026-03-04T10:00:00Z", items.getFirst().lastFileGenerated());
		assertTrue(items.getFirst().formats().stream().allMatch(format ->
				DownloadFormatStatus.AVAILABLE.equals(format.status())));
		verify(geoServerWfsClient, never()).countFeatures(anyString(), anyString(), anyString());
		verify(geoServerWfsClient, never()).fetchLatestAttributeValue(anyString(), anyString(), anyString());
		verify(territoryFilterBuilder, never()).buildCqlFilter(any(), anyString(), any());
	}

	@Test
	void search_ShouldStayAvailableWhenTheObjectHasNoDataUpdatedAt() {
		DownloadSearchRequest request = new DownloadSearchRequest();
		request.setLevel2("DF");

		when(downloadConfigService.getEnabledThemes()).thenReturn(List.of(areaTheme));
		when(preGeneratedGeoFileService.findPublished("DF", null, "area_of_interest", "csv"))
				.thenReturn(java.util.Optional.of(new PreGeneratedGeoFileService.PublishedGeoFile(
						"2026-03-04T10:00:00Z",
						null)));

		List<DownloadItemResponse> items = downloadService.search(request);

		assertNull(items.getFirst().lastUpdate());
		assertEquals("2026-03-04T10:00:00Z", items.getFirst().lastFileGenerated());
		assertTrue(items.getFirst().formats().stream().anyMatch(format ->
				DownloadFormatStatus.AVAILABLE.equals(format.status())));
		verify(geoServerWfsClient, never()).countFeatures(anyString(), anyString(), anyString());
		verify(geoServerWfsClient, never()).fetchLatestAttributeValue(anyString(), anyString(), anyString());
	}

	@Test
	void search_ShouldLeaveLastFileGeneratedEmptyWhenTheObjectIsMissing() {
		DownloadSearchRequest request = new DownloadSearchRequest();
		request.setLevel2("DF");

		when(downloadConfigService.getEnabledThemes()).thenReturn(List.of(areaTheme));
		when(downloadConfigService.resolveWfsBaseUrl()).thenReturn("http://localhost:22669/geoserver/dsp/wfs");
		when(territoryFilterBuilder.buildCqlFilter(areaTheme, "DF", null))
				.thenReturn("territory_level_3_id IN ('5300108')");
		when(geoServerWfsClient.countFeatures(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(2L);
		when(geoServerWfsClient.fetchLatestAttributeValue(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(java.util.Optional.of("2026-09-01T12:00:00Z"));

		List<DownloadItemResponse> items = downloadService.search(request);

		assertEquals("2026-09-01T12:00:00Z", items.getFirst().lastUpdate());
		assertNull(items.getFirst().lastFileGenerated());
	}

	@Test
	void downloadFeaturesBundle_ShouldReturnZipWithAvailableThemes() throws Exception {
		when(areaOfInterestRepository.existsById("DEMO-001")).thenReturn(true);
		when(downloadConfigService.getEnabledThemes()).thenReturn(List.of(areaTheme, linkedTheme));
		when(downloadConfigService.resolveWfsBaseUrl()).thenReturn("http://localhost:22669/geoserver/dsp/wfs");
		when(territoryFilterBuilder.buildAoiScopedCqlFilter(areaTheme, "DEMO-001"))
				.thenReturn("id = 'DEMO-001'");
		when(territoryFilterBuilder.buildAoiScopedCqlFilter(linkedTheme, "DEMO-001"))
				.thenReturn("area_of_interest_id = 'DEMO-001'");
		when(geoServerWfsClient.countFeatures(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(1L);
		when(geoServerWfsClient.countFeatures(anyString(), eq("dsp:generic-layer"), anyString()))
				.thenReturn(1L);
		when(geoServerWfsClient.downloadCsv(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn("id\nDEMO-001\n".getBytes());
		when(geoServerWfsClient.downloadCsv(anyString(), eq("dsp:generic-layer"), anyString()))
				.thenReturn("area_of_interest_id\nDEMO-001\n".getBytes());
		when(downloadFileNameBuilder.buildForAoi("DEMO-001", "Area of interest", "csv"))
				.thenReturn("area-of-interest_demo-001.csv");
		when(downloadFileNameBuilder.buildForAoi("DEMO-001", "Generic layer", "csv"))
				.thenReturn("generic-layer_demo-001.csv");
		when(downloadFileNameBuilder.buildBundleArchiveName("DEMO-001")).thenReturn("demo-001_features.zip");
		when(featuresBundleZipBuilder.build(anyMap())).thenReturn(new byte[] { 80, 75, 3, 4 });

		ResponseEntity<byte[]> response = downloadService.downloadFeaturesBundle("DEMO-001", "csv");

		assertEquals(HttpStatus.OK, response.getStatusCode());
		assertEquals("application/zip", response.getHeaders().getContentType().toString());
		assertTrue(response.getHeaders().getFirst("Content-Disposition").contains("demo-001_features.zip"));
		@SuppressWarnings("unchecked")
		ArgumentCaptor<Map<String, byte[]>> entries = ArgumentCaptor.forClass(Map.class);
		verify(featuresBundleZipBuilder).build(entries.capture());
		assertEquals(
				Set.of(
						"area-of-interest_demo-001.csv",
						"generic-layer_demo-001.csv"
				),
				entries.getValue().keySet()
		);
		verify(geoServerWfsClient, never()).downloadGpkg(anyString(), anyString(), anyString());
	}

	@Test
	void downloadFeaturesBundle_ShouldIncludeOnlyGpkgWhenThatFormatIsRequested() throws Exception {
		when(areaOfInterestRepository.existsById("DEMO-001")).thenReturn(true);
		when(downloadConfigService.getEnabledThemes()).thenReturn(List.of(areaTheme, linkedTheme));
		when(downloadConfigService.resolveWfsBaseUrl()).thenReturn("http://localhost:22669/geoserver/dsp/wfs");
		when(territoryFilterBuilder.buildAoiScopedCqlFilter(areaTheme, "DEMO-001"))
				.thenReturn("id = 'DEMO-001'");
		when(geoServerWfsClient.countFeatures(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(1L);
		when(geoServerWfsClient.downloadGpkg(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(new byte[] { 1, 2, 3 });
		when(downloadFileNameBuilder.buildForAoi("DEMO-001", "Area of interest", "gpkg"))
				.thenReturn("area-of-interest_demo-001.gpkg");
		when(downloadFileNameBuilder.buildBundleArchiveName("DEMO-001")).thenReturn("demo-001_features.zip");
		when(featuresBundleZipBuilder.build(anyMap())).thenReturn(new byte[] { 80, 75, 3, 4 });

		ResponseEntity<byte[]> response = downloadService.downloadFeaturesBundle("DEMO-001", "gpkg");

		assertEquals(HttpStatus.OK, response.getStatusCode());
		@SuppressWarnings("unchecked")
		ArgumentCaptor<Map<String, byte[]>> entries = ArgumentCaptor.forClass(Map.class);
		verify(featuresBundleZipBuilder).build(entries.capture());
		assertEquals(Set.of("area-of-interest_demo-001.gpkg"), entries.getValue().keySet());
		verify(geoServerWfsClient, never()).downloadCsv(anyString(), anyString(), anyString());
		verify(territoryFilterBuilder, never()).buildAoiScopedCqlFilter(linkedTheme, "DEMO-001");
	}

	@Test
	void downloadFeaturesBundle_ShouldRejectAnUnsupportedFormat() {
		ResponseStatusException exception = assertThrows(
				ResponseStatusException.class,
				() -> downloadService.downloadFeaturesBundle("DEMO-001", "shp")
		);

		assertEquals(HttpStatus.BAD_REQUEST, exception.getStatusCode());
		verify(areaOfInterestRepository, never()).existsById(anyString());
	}

	@Test
	void downloadFeaturesBundle_ShouldReturnNotFoundWhenAoiDoesNotExist() {
		when(areaOfInterestRepository.existsById("UNKNOWN")).thenReturn(false);

		ResponseStatusException exception = assertThrows(
				ResponseStatusException.class,
				() -> downloadService.downloadFeaturesBundle("UNKNOWN", "csv")
		);

		assertEquals(HttpStatus.NOT_FOUND, exception.getStatusCode());
	}

	@Test
	void downloadFeaturesBundle_ShouldReturnNotFoundWhenNoThemesHaveFeatures() {
		when(areaOfInterestRepository.existsById("DEMO-001")).thenReturn(true);
		when(downloadConfigService.getEnabledThemes()).thenReturn(List.of(areaTheme));
		when(downloadConfigService.resolveWfsBaseUrl()).thenReturn("http://localhost:22669/geoserver/dsp/wfs");
		when(territoryFilterBuilder.buildAoiScopedCqlFilter(areaTheme, "DEMO-001"))
				.thenReturn("id = 'DEMO-001'");
		when(geoServerWfsClient.countFeatures(anyString(), eq("dsp:area-of-interest"), anyString()))
				.thenReturn(0L);

		ResponseStatusException exception = assertThrows(
				ResponseStatusException.class,
				() -> downloadService.downloadFeaturesBundle("DEMO-001", "csv")
		);

		assertEquals(HttpStatus.NOT_FOUND, exception.getStatusCode());
	}

	private static GeoServerWfsClient.OpenedWfsDownload wfsBody(byte[] bytes) {
		return new GeoServerWfsClient.OpenedWfsDownload(new ByteArrayInputStream(bytes), bytes.length);
	}

	private static byte[] bodyBytes(ResponseEntity<Resource> response) {
		assertNotNull(response.getBody());
		try (var in = response.getBody().getInputStream()) {
			return in.readAllBytes();
		} catch (IOException ex) {
			throw new java.io.UncheckedIOException(ex);
		}
	}
}
