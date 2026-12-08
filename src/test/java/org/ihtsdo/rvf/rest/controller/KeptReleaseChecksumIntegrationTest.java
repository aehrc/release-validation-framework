package org.ihtsdo.rvf.rest.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.Filter;
import org.ihtsdo.rvf.App;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.web.WebAppConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Keeping a release through the API, and reading back which bytes are kept
 * under its name.
 *
 * <p>A pipeline decides whether to upload a previous release by comparing a
 * checksum it trusts with the one {@code GET /releases?detail=true} reports.
 * These tests drive the real application in DuckDB mode, through the real
 * security filter, with the headers the gateway sets from the caller's token.
 */
@SpringBootTest(classes = {App.class}, properties = {
		"rvf.execution.engine=duckdb",
		// As in DuckDbEngineContextTest: nothing listens here, so the context
		// can only start by never opening a database connection.
		"spring.datasource.url=jdbc:mysql://192.0.2.1:1/nothing-here",
		"spring.datasource.username=nobody",
		"spring.datasource.password=nothing",
		"rvf.release.storage.useCloud=false",
		"rvf.release.storage.readonly=false"})
@ActiveProfiles("test")
@WebAppConfiguration
class KeptReleaseChecksumIntegrationTest {

	// Relative, because ResourceConfiguration strips a leading '/' from the
	// store path; see StoredReleaseCatalogueTest.
	private static final Path STORE = Path.of("target", "kept-release-it-" + System.nanoTime());

	private static final String NAME = "CSIRO_AUEdition_PRODUCTION_32506021000036107-20261130T100001Z-ALL.zip";

	private final ObjectMapper json = new ObjectMapper();

	@Autowired
	private WebApplicationContext ctx;

	private MockMvc mockMvc;

	@DynamicPropertySource
	static void store(DynamicPropertyRegistry registry) {
		registry.add("rvf.release.storage.local.path", () -> STORE + "/");
	}

	@BeforeEach
	void setUp() throws IOException {
		deleteStore();
		Files.createDirectories(STORE);
		mockMvc = MockMvcBuilders.webAppContextSetup(ctx)
				.addFilters(ctx.getBean("springSecurityFilterChain", Filter.class))
				.build();
	}

	@AfterAll
	static void deleteStore() throws IOException {
		if (Files.isDirectory(STORE)) {
			try (var paths = Files.walk(STORE)) {
				for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
					Files.delete(path);
				}
			}
		}
	}

	@Test
	void aKeptReleaseIsListedWithItsChecksumAndWhoKeptIt() throws Exception {
		byte[] bytes = "PK\u0003\u0004 the November ALL zip".getBytes();

		keep(bytes, "ncts-pipeline");

		Map<String, Object> kept = detailFor(NAME);
		assertEquals(sha256(bytes), kept.get("sha256"));
		assertEquals(bytes.length, ((Number) kept.get("sizeBytes")).intValue());
		assertEquals("ncts-pipeline", kept.get("keptBy"),
				"the user the gateway authenticated, so an upload can be traced to its caller");
		assertNotNull(kept.get("keptAt"));
	}

	@Test
	void keepingTheSameNameAgainReplacesThePackageAndItsChecksum() throws Exception {
		byte[] siZip = "PK\u0003\u0004 SI's production zip".getBytes();
		byte[] ourZip = "PK\u0003\u0004 the zip NCTS shipped".getBytes();

		keep(siZip, "someone-by-hand");
		keep(ourZip, "ncts-pipeline");

		Map<String, Object> kept = detailFor(NAME);
		assertEquals(sha256(ourZip), kept.get("sha256"),
				"the checksum is of what is stored now, which is what a validation will read");
		assertEquals("ncts-pipeline", kept.get("keptBy"));
	}

	@Test
	void thePlainListIsStillOnlyTheNames() throws Exception {
		// Pipelines and SI's tooling parse GET /releases as a JSON list of
		// names. The checksum record kept beside each package must not appear
		// in it, and the shape must not change.
		keep("PK\u0003\u0004 a release".getBytes(), "ncts-pipeline");

		String body = mockMvc.perform(authenticated(get("/releases")))
				.andExpect(status().isOk())
				.andReturn().getResponse().getContentAsString();

		assertEquals(List.of(NAME), json.readValue(body, new TypeReference<List<String>>() { }));
	}

	private void keep(byte[] bytes, String username) throws Exception {
		mockMvc.perform(authenticated(multipart("/releases/kept/20261130")
								.file(new MockMultipartFile("file", NAME, "application/zip", bytes)), username))
				.andExpect(status().isOk());
	}

	private Map<String, Object> detailFor(String name) throws Exception {
		String body = mockMvc.perform(authenticated(get("/releases").param("detail", "true")))
				.andExpect(status().isOk())
				.andReturn().getResponse().getContentAsString();
		List<Map<String, Object>> releases = json.readValue(body, new TypeReference<>() { });
		return releases.stream()
				.filter(release -> name.equals(release.get("name")))
				.findFirst()
				.orElseThrow(() -> new AssertionError(name + " is not listed in " + body));
	}

	private static MockHttpServletRequestBuilder authenticated(MockHttpServletRequestBuilder request) {
		return authenticated(request, "ncts-pipeline");
	}

	private static MockHttpServletRequestBuilder authenticated(MockHttpServletRequestBuilder request,
			String username) {
		return request.header("X-AUTH-username", username)
				.header("X-AUTH-roles", "")
				.header("X-AUTH-token", "test-token");
	}

	private static String sha256(byte[] bytes) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
	}
}
