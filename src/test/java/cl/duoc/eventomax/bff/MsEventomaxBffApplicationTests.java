package cl.duoc.eventomax.bff;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "management.endpoints.web.exposure.include=health,info")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import(MsEventomaxBffApplicationTests.TestEndpoint.class)
class MsEventomaxBffApplicationTests {

	private static final LocalJwtIssuer ISSUER = LocalJwtIssuer.start();
	private static final LocalDownstreamServer PRODUCTIONS = LocalDownstreamServer.start();
	private static final LocalDownstreamServer CATALOG = LocalDownstreamServer.start();
	private static final LocalDownstreamServer REPORT = LocalDownstreamServer.start();
	private static final LocalDownstreamServer AUDIT = LocalDownstreamServer.start();

	@Autowired
	private MockMvc mockMvc;

	@DynamicPropertySource
	static void jwtProperties(DynamicPropertyRegistry registry) {
		registry.add("ENTRA_ISSUER_URI", ISSUER::issuer);
		registry.add("ENTRA_AUDIENCE", () -> LocalJwtIssuer.AUDIENCE);
		registry.add("PRODUCTIONS_BASE_URL", PRODUCTIONS::baseUrl);
		registry.add("CATALOG_BASE_URL", CATALOG::baseUrl);
		registry.add("REPORT_BASE_URL", REPORT::baseUrl);
		registry.add("AUDIT_BASE_URL", AUDIT::baseUrl);
		registry.add("KAFKA_ADMIN_BASE_URL", PRODUCTIONS::baseUrl);
	}

	@BeforeEach
	void resetDownstreams() {
		PRODUCTIONS.reset();
		CATALOG.reset();
		REPORT.reset();
		AUDIT.reset();
	}

	@AfterAll
	static void stopIssuer() {
		ISSUER.close();
		PRODUCTIONS.close();
		CATALOG.close();
		REPORT.close();
		AUDIT.close();
	}

	@Test
	void contextLoads() {
	}

	@Test
	void acceptsValidJwt() throws Exception {
		String token = ISSUER.sign(ISSUER.validClaims());

		this.mockMvc.perform(get("/test/protected").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isOk())
				.andExpect(content().string("authenticated"));
	}

	@Test
	void rejectsWrongAudience() throws Exception {
		assertRejected(ISSUER.sign(ISSUER.validClaims().audience("another-api")));
	}

	@Test
	void rejectsWrongIssuer() throws Exception {
		assertRejected(ISSUER.sign(ISSUER.validClaims().issuer("https://untrusted.example.test")));
	}

	@Test
	void rejectsExpiredToken() throws Exception {
		Instant now = Instant.now();
		assertRejected(ISSUER.sign(ISSUER.validClaims()
				.issueTime(Date.from(now.minusSeconds(900)))
				.notBeforeTime(Date.from(now.minusSeconds(900)))
				.expirationTime(Date.from(now.minusSeconds(300)))));
	}

	@Test
	void rejectsTokenBeforeNotBefore() throws Exception {
		Instant now = Instant.now();
		assertRejected(ISSUER.sign(ISSUER.validClaims()
				.notBeforeTime(Date.from(now.plusSeconds(300)))
				.expirationTime(Date.from(now.plusSeconds(600)))));
	}

	@Test
	void rejectsInvalidSignature() throws Exception {
		assertRejected(ISSUER.signWithUntrustedKey(ISSUER.validClaims()));
	}

	@Test
	void rejectsMissingAudience() throws Exception {
		assertRejected(ISSUER.sign(ISSUER.validClaims().claim("aud", null)));
	}

	@Test
	void rejectsMalformedToken() throws Exception {
		assertRejected("not-a-jwt");
	}

	@ParameterizedTest
	@ValueSource(strings = { "/actuator/health", "/actuator/info" })
	void permitsPublicActuatorEndpoints(String path) throws Exception {
		this.mockMvc.perform(get(path)).andExpect(status().isOk());
	}

	@ParameterizedTest
	@ValueSource(strings = { "/test/protected", "/actuator/env", "/actuator/health/private", "/unknown" })
	void requiresAuthenticationForOtherPaths(String path) throws Exception {
		this.mockMvc.perform(get(path))
				.andExpect(status().isUnauthorized())
				.andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, startsWith("Bearer")));
	}

	@Test
	void acceptsBearerPostWithoutCsrfAndDoesNotCreateSession() throws Exception {
		String token = ISSUER.sign(ISSUER.validClaims());

		var result = this.mockMvc.perform(post("/test/protected")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isOk())
				.andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
				.andReturn();

		assertThat(result.getRequest().getSession(false)).isNull();
		this.mockMvc.perform(get("/test/protected")).andExpect(status().isUnauthorized());
	}

	@Test
	void rejectsUnauthenticatedPost() throws Exception {
		this.mockMvc.perform(post("/test/protected")).andExpect(status().isUnauthorized());
	}

	@Test
	void doesNotExposeSessionLogout() throws Exception {
		this.mockMvc.perform(post("/logout")).andExpect(status().isUnauthorized());
	}

	@Test
	void permitsCorsPreflightWithoutAuthentication() throws Exception {
		this.mockMvc.perform(request(HttpMethod.OPTIONS, "/api/catalog")
				.header(HttpHeaders.ORIGIN, "http://localhost:4200")
				.header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
				.header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "authorization,content-type"))
				.andExpect(status().is2xxSuccessful());
	}

	@Test
	void rejectsUnauthenticatedGetCatalog() throws Exception {
		this.mockMvc.perform(get("/api/catalog"))
				.andExpect(status().isUnauthorized());
	}

	private void assertRejected(String token) throws Exception {
		this.mockMvc.perform(get("/test/protected").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isUnauthorized())
				.andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, startsWith("Bearer")));
	}

	@ParameterizedTest(name = "{0} {1} with {2} -> {3}")
	@CsvSource(textBlock = """
			GET,  /api/productions/42,        Admin,       200
			GET,  /api/productions/42,        Productor,   200
			GET,  /api/productions/42,        Organizador, 200
			GET,  /api/productions/42,        Auditor,     403
			GET,  /api/productions/42/services, Admin,       200
			GET,  /api/productions/42/services, Productor,   200
			GET,  /api/productions/42/services, Organizador, 200
			GET,  /api/productions/42/services, Auditor,     403
			POST, /api/productions/42/quote-command/republish, Admin,       200
			POST, /api/productions/42/quote-command/republish, Productor,   200
			POST, /api/productions/42/quote-command/republish, Organizador, 403
			POST, /api/productions/42/quote-command/republish, Auditor,     403
			POST, /api/productions,           Admin,       403
			POST, /api/productions,           Productor,   200
			POST, /api/productions,           Organizador, 200
			POST, /api/productions,           Auditor,     403
			PUT,  /api/productions/42/status, Admin,       200
			PUT,  /api/productions/42/status, Productor,   200
			PUT,  /api/productions/42/status, Organizador, 403
			PUT,  /api/productions/42/status, Auditor,     403
			GET,  /api/catalog/services,      Admin,       200
			GET,  /api/catalog/services,      Productor,   200
			GET,  /api/catalog/services,      Organizador, 403
			GET,  /api/catalog/services,      Auditor,     403
			GET,  /api/catalog/services/42,   Admin,       200
			GET,  /api/catalog/services/42,   Productor,   200
			GET,  /api/catalog/services/42,   Organizador, 403
			GET,  /api/catalog/services/42,   Auditor,     403
			POST, /api/catalog/services,      Admin,       200
			POST, /api/catalog/services,      Productor,   403
			POST, /api/catalog/services,      Organizador, 403
			POST, /api/catalog/services,      Auditor,     403
			PUT,  /api/catalog/services/42,   Admin,       200
			PUT,  /api/catalog/services/42,   Productor,   403
			PUT,  /api/catalog/services/42,   Organizador, 403
			PUT,  /api/catalog/services/42,   Auditor,     403
			GET,  /api/catalog/equipment,     Admin,       200
			GET,  /api/catalog/equipment,     Productor,   200
			GET,  /api/catalog/equipment,     Organizador, 403
			GET,  /api/catalog/equipment,     Auditor,     403
			POST, /api/catalog/equipment,     Admin,       200
			POST, /api/catalog/equipment,     Productor,   403
			POST, /api/catalog/equipment,     Organizador, 403
			POST, /api/catalog/equipment,     Auditor,     403
			PUT,  /api/catalog/equipment/42,   Admin,       200
			PUT,  /api/catalog/equipment/42,   Productor,   403
			PUT,  /api/catalog/equipment/42,   Organizador, 403
			PUT,  /api/catalog/equipment/42,   Auditor,     403
			GET,  /api/catalog/reservations/production/42, Admin, 200
			GET,  /api/catalog/reservations/production/42, Productor, 200
			GET,  /api/catalog/reservations/production/42, Organizador, 200
			GET,  /api/catalog/reservations/production/42, Auditor, 403
			GET,  /api/report/summary,        Admin,       404
			GET,  /api/report/summary,        Productor,   403
			GET,  /api/report/summary,        Organizador, 403
			GET,  /api/report/summary,        Auditor,     403
			GET,  /api/audit/events,          Admin,       404
			GET,  /api/audit/events,          Productor,   403
			GET,  /api/audit/events,          Organizador, 403
			GET,  /api/audit/events,          Auditor,     404
			GET,  /api/report/kpis,           Admin,       200
			GET,  /api/report/kpis,           Productor,   403
			GET,  /api/report/kpis,           Organizador, 403
			GET,  /api/report/kpis,           Auditor,     403
			GET,  /api/report/top-services,   Admin,       200
			GET,  /api/report/top-services,   Productor,   403
			GET,  /api/report/top-services,   Organizador, 403
			GET,  /api/report/top-services,   Auditor,     403
			GET,  /api/audit/timeline,        Admin,       200
			GET,  /api/audit/timeline,        Auditor,     200
			GET,  /api/audit/timeline,        Productor,   403
			GET,  /api/audit/timeline,        Organizador, 403
			""")
	void enforcesRoleMatrix(String method, String path, String role, int expectedStatus) throws Exception {
		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", role));

		var result = this.mockMvc.perform(request(HttpMethod.valueOf(method), path)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().is(expectedStatus));
		if (expectedStatus == 200) {
			result.andExpect(content().string("authenticated"));
			int expectedDownstreams = (path.startsWith("/api/catalog/reservations/production/") && "Organizador".equals(role)) ? 2 : 1;
			assertThat(downstreamRequestCount()).isEqualTo(expectedDownstreams);
		}
		else if (expectedStatus == 403) {
			result.andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE,
					containsString("error=\"insufficient_scope\"")));
		}
		if (expectedStatus != 200) {
			assertThat(downstreamRequestCount()).isZero();
		}
	}

	@ParameterizedTest
	@MethodSource("domainRequests")
	void requiresAccessAsUserEvenWithCorrectRole(String method, String path, String role) throws Exception {
		assertForbidden(method, path, ISSUER.sign(ISSUER.validClaims(null, role)));
		assertForbidden(method, path, ISSUER.sign(ISSUER.validClaims("another_scope", role)));
	}

	@ParameterizedTest
	@MethodSource("domainRequests")
	void requiresRoleEvenWithCorrectScope(String method, String path, String role) throws Exception {
		assertForbidden(method, path, ISSUER.sign(ISSUER.validClaims("access_as_user").claim("roles", null)));
		assertForbidden(method, path,
				ISSUER.sign(ISSUER.validClaims("access_as_user", role.toLowerCase(Locale.ROOT))));
	}

	@ParameterizedTest
	@MethodSource("domainRequests")
	void rejectsMissingOrInvalidBearerOnDomainRoutes(String method, String path, String role) throws Exception {
		this.mockMvc.perform(request(HttpMethod.valueOf(method), path))
				.andExpect(status().isUnauthorized())
				.andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, startsWith("Bearer")));

		String token = ISSUER.signWithUntrustedKey(ISSUER.validClaims("access_as_user", role));
		this.mockMvc.perform(request(HttpMethod.valueOf(method), path)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isUnauthorized())
				.andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, containsString("error=\"invalid_token\"")));
		assertThat(downstreamRequestCount()).isZero();
	}

	@ParameterizedTest
	@CsvSource(textBlock = """
			GET, /api/productions, 200
			GET, /api/catalog, 404
			GET, /api/report, 404
			GET, /api/audit, 404
			GET, /api/productions/42/details, 404
			PUT, /api/catalog/services/42/details, 404
			""")
	void appliesWildcardRulesToRootAndNestedPaths(String method, String path, int expectedStatus) throws Exception {
		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Admin"));
		this.mockMvc.perform(request(HttpMethod.valueOf(method), path)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().is(expectedStatus));
		assertThat(downstreamRequestCount()).isEqualTo(expectedStatus == 200 ? 1 : 0);

		assertForbidden(method, path, ISSUER.sign(ISSUER.validClaims()));
	}

	@ParameterizedTest
	@CsvSource(textBlock = """
			POST, /api/productions/42, 405
			PUT, /api/productions/42/details, 404
			PUT, /api/productions/42/extra/status, 404
			DELETE, /api/catalog/services/42, 405
			POST, /api/other/summary, 404
			""")
	void unspecifiedRoutesOnlyRequireAuthentication(String method, String path, int expectedStatus) throws Exception {
		this.mockMvc.perform(request(HttpMethod.valueOf(method), path)).andExpect(status().isUnauthorized());

		String token = ISSUER.sign(ISSUER.validClaims());
		this.mockMvc.perform(request(HttpMethod.valueOf(method), path)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().is(expectedStatus));
		assertThat(downstreamRequestCount()).isZero();
	}

	@ParameterizedTest
	@CsvSource(textBlock = """
			POST, /actuator/health
			POST, /actuator/info
			HEAD, /actuator/health
			HEAD, /actuator/info
			""")
	void onlyGetIsPublicForActuator(String method, String path) throws Exception {
		this.mockMvc.perform(request(HttpMethod.valueOf(method), path)).andExpect(status().isUnauthorized());
	}

	@Test
	void acceptsAnyAllowedRoleAlongsideOtherRolesAndScopes() throws Exception {
		String token = ISSUER.sign(ISSUER.validClaims("another_scope access_as_user", "Auditor", "Productor"));
		this.mockMvc.perform(post("/api/productions").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isOk());
	}

	private void assertForbidden(String method, String path, String token) throws Exception {
		int before = downstreamRequestCount();
		this.mockMvc.perform(request(HttpMethod.valueOf(method), path)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isForbidden())
				.andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, startsWith("Bearer")))
				.andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, containsString("error=\"insufficient_scope\"")));
		assertThat(downstreamRequestCount()).isEqualTo(before);
	}

	private static int downstreamRequestCount() {
		return PRODUCTIONS.requests().size() + CATALOG.requests().size()
				+ REPORT.requests().size() + AUDIT.requests().size();
	}

	@ParameterizedTest(name = "routes {0} {1} -> {3}")
	@CsvSource(textBlock = """
			POST, /api/productions, Organizador, 201
			GET, /api/productions/42, Productor, 200
			GET, /api/productions/42/services, Productor, 200
			POST, /api/productions/42/quote-command/republish, Productor, 200
			GET, /api/productions, Productor, 200
			PUT, /api/productions/42/status, Productor, 202
			GET, /api/catalog/services, Productor, 200
			GET, /api/catalog/services/42, Productor, 200
			POST, /api/catalog/services, Admin, 201
			PUT, /api/catalog/services/service-42, Admin, 200
			GET, /api/catalog/equipment, Productor, 200
			POST, /api/catalog/equipment, Admin, 201
			GET, /api/catalog/reservations/production/42, Productor, 200
			GET, /api/report/kpis, Admin, 200
			GET, /api/report/top-services, Admin, 501
			GET, /api/audit/timeline, Auditor, 200
			GET, /api/audit/timeline, Admin, 200
			""")
	void routesApprovedContracts(String method, String path, String role, int downstreamStatus) throws Exception {
		LocalDownstreamServer downstream;
		if (path.startsWith("/api/productions")) {
			downstream = PRODUCTIONS;
		}
		else if (path.startsWith("/api/catalog")) {
			downstream = CATALOG;
		}
		else if (path.startsWith("/api/report")) {
			downstream = REPORT;
		}
		else if (path.startsWith("/api/audit")) {
			downstream = AUDIT;
		}
		else {
			throw new IllegalArgumentException("Unknown path: " + path);
		}
		byte[] response = downstreamStatus == 501
				? "{\"type\":\"about:blank\",\"title\":\"Not Implemented\",\"status\":501}\n".getBytes(StandardCharsets.UTF_8)
				: "{ \"id\": \"42\", \"description\": \"Respuesta íntegra\" }\n".getBytes(StandardCharsets.UTF_8);
		String contentType = downstreamStatus == 501 ? "application/problem+json" : "application/json;charset=UTF-8";
		String location = path + "/created-42";
		downstream.respond(downstreamStatus, response, downstreamStatus == 201
				? Map.of("Content-Type", contentType, "Location", location)
				: Map.of("Content-Type", contentType));
		byte[] body = method.equals("GET") ? new byte[0]
				: "{ \"value\": \"payload opaco ñ\" }\n".getBytes(StandardCharsets.UTF_8);
		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", role));
		var outgoing = request(HttpMethod.valueOf(method), path)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
				.header(HttpHeaders.ACCEPT, "application/json")
				.content(body);
		if (body.length > 0) {
			outgoing.contentType(contentType);
		}
		var result = this.mockMvc.perform(outgoing)
				.andExpect(status().is(downstreamStatus))
				.andExpect(content().bytes(response))
				.andExpect(header().string(HttpHeaders.CONTENT_TYPE, contentType));
		if (downstreamStatus == 201) {
			result.andExpect(header().string(HttpHeaders.LOCATION, location));
		}
		assertThat(downstream.requests()).hasSize(1);
		for (LocalDownstreamServer other : List.of(PRODUCTIONS, CATALOG, REPORT, AUDIT)) {
			if (other != downstream) {
				assertThat(other.requests()).isEmpty();
			}
		}
		var captured = downstream.requests().getFirst();
		assertThat(captured.method()).isEqualTo(method);
		assertThat(captured.path()).isEqualTo(path);
		assertThat(captured.body()).isEqualTo(body);
		assertThat(captured.headers().getFirst(HttpHeaders.ACCEPT)).isEqualTo("application/json");
		assertThat(("Bearer " + token).equals(captured.headers().getFirst(HttpHeaders.AUTHORIZATION)))
				.as("Original Bearer token preserved without printing it").isTrue();
		if (body.length > 0) {
			assertThat(captured.headers().getFirst(HttpHeaders.CONTENT_TYPE)).isEqualTo(contentType);
		}
	}

	@Test
	void preservesRawQueryIncludingRepeatedParametersAndEncoding() throws Exception {
		String query = "status=CONFIRMADO&from=2026-09-01&to=2026-09-30"
				+ "&tag=a%2Bb&other=first&tag=a+b&empty=&flag&filter=%7B%22a%22%3A1%7D";
		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Productor"));
		this.mockMvc.perform(get(URI.create("/api/productions?" + query))
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)).andExpect(status().isOk());

		assertThat(PRODUCTIONS.requests()).hasSize(1);
		assertThat(PRODUCTIONS.requests().getFirst().query()).isEqualTo(query);
	}

	@Test
	void preservesEncodedPathWithoutDoubleEncoding() throws Exception {
		String path = "/api/productions/evento-%C3%B1";
		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Productor"));
		this.mockMvc.perform(get(URI.create(path)).header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isOk());

		assertThat(PRODUCTIONS.requests().getFirst().path()).isEqualTo(path);
	}

	@ParameterizedTest
	@ValueSource(ints = { 400, 401, 403, 404, 409, 500 })
	void preservesDownstreamErrors(int downstreamStatus) throws Exception {
		byte[] body = "{\"error\":\"respuesta del dominio\"}".getBytes(StandardCharsets.UTF_8);
		PRODUCTIONS.respond(downstreamStatus, body, Map.of("Content-Type", "application/problem+json"));
		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Organizador"));
		this.mockMvc.perform(post("/api/productions").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().is(downstreamStatus))
				.andExpect(content().bytes(body))
				.andExpect(header().string(HttpHeaders.CONTENT_TYPE, "application/problem+json"));
		assertThat(PRODUCTIONS.requests()).hasSize(1);
	}

	@Test
	void doesNotFollowDownstreamRedirects() throws Exception {
		String location = CATALOG.baseUrl() + "/must-not-receive-bearer";
		PRODUCTIONS.respond(302, new byte[0], Map.of("Location", location));
		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Productor"));
		this.mockMvc.perform(get("/api/productions/42").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isFound())
				.andExpect(header().string(HttpHeaders.LOCATION, location));
		assertThat(PRODUCTIONS.requests()).hasSize(1);
		assertThat(CATALOG.requests()).isEmpty();
	}

	@Test
	void forwardsOpaqueBodyWithoutDomainOrJsonValidation() throws Exception {
		byte[] body = new byte[] { 0, 1, 2, (byte) 255, '{' };
		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Admin"));
		this.mockMvc.perform(post("/api/catalog/services").contentType("application/json").content(body)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)).andExpect(status().isOk());
		assertThat(CATALOG.requests().getFirst().body()).isEqualTo(body);
	}

	@Test
	void onlyCopiesApprovedHeaders() throws Exception {
		PRODUCTIONS.respond(200, new byte[] { 1, 2, 3 }, Map.of(
				"Content-Type", "application/octet-stream", "Connection", "close",
				"Set-Cookie", "test-cookie=value", "X-Internal", "downstream-only"));
		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Organizador"));
		this.mockMvc.perform(post("/api/productions")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
				.header(HttpHeaders.HOST, "untrusted.example.test")
				.header(HttpHeaders.CONNECTION, "close")
				.header(HttpHeaders.CONTENT_LENGTH, "999")
				.header(HttpHeaders.COOKIE, "client-cookie=value")
				.header("X-Internal", "client-only")
				.header(HttpHeaders.ACCEPT, "application/json", "application/octet-stream")
				.content(new byte[] { 1, 2, 3 }))
				.andExpect(status().isOk())
				.andExpect(header().doesNotExist(HttpHeaders.CONNECTION))
				.andExpect(header().doesNotExist(HttpHeaders.TRANSFER_ENCODING))
				.andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
				.andExpect(header().doesNotExist("X-Internal"));

		var captured = PRODUCTIONS.requests().getFirst();
		assertThat(captured.headers().getFirst(HttpHeaders.HOST)).isEqualTo(PRODUCTIONS.baseUrl().getAuthority());
		assertThat(captured.headers().getFirst(HttpHeaders.CONNECTION)).isNotEqualTo("close");
		assertThat(captured.headers().getFirst(HttpHeaders.CONTENT_LENGTH)).isNotEqualTo("999");
		assertThat(captured.headers().getFirst(HttpHeaders.COOKIE)).isNull();
		assertThat(captured.headers().getFirst("X-Internal")).isNull();
		assertThat(captured.headers().getAccept()).hasSize(2);
	}

	@Test
	void preservesNoContentResponse() throws Exception {
		CATALOG.respond(204, new byte[0], Map.of());
		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Admin"));
		this.mockMvc.perform(request(HttpMethod.PUT, "/api/catalog/services/42")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isNoContent()).andExpect(content().bytes(new byte[0]));
	}

	@ParameterizedTest
	@ValueSource(strings = { "/api/productions", "/api/productions/42", "/api/catalog/services" })
	void doesNotRouteImplicitHeadRequests(String path) throws Exception {
		String token = ISSUER.sign(ISSUER.validClaims());
		this.mockMvc.perform(request(HttpMethod.HEAD, path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isMethodNotAllowed());
		assertThat(downstreamRequestCount()).isZero();
	}

	private static Stream<Arguments> domainRequests() {
		return Stream.of(
				Arguments.of("GET", "/api/productions/42", "Productor"),
				Arguments.of("GET", "/api/productions/42/services", "Productor"),
				Arguments.of("POST", "/api/productions/42/quote-command/republish", "Productor"),
				Arguments.of("POST", "/api/productions", "Organizador"),
				Arguments.of("PUT", "/api/productions/42/status", "Productor"),
				Arguments.of("GET", "/api/catalog/services", "Productor"),
				Arguments.of("GET", "/api/catalog/services/42", "Productor"),
				Arguments.of("POST", "/api/catalog/services", "Admin"),
				Arguments.of("PUT", "/api/catalog/services/42", "Admin"),
				Arguments.of("GET", "/api/report/summary", "Admin"),
				Arguments.of("GET", "/api/audit/events", "Auditor"),
				Arguments.of("GET", "/api/report/kpis", "Admin"),
				Arguments.of("GET", "/api/report/top-services", "Admin"),
				Arguments.of("GET", "/api/audit/timeline", "Auditor"));
	}

	@Test
	void allowsPublicGetApiDocsAndSwaggerUiWithoutAuthentication() throws Exception {
		this.mockMvc.perform(get("/v3/api-docs"))
				.andExpect(status().isOk())
				.andExpect(content().string(containsString("openapi")))
				.andExpect(content().string(containsString("EventoMax BFF API")))
				.andExpect(content().string(containsString("/api/productions")))
				.andExpect(content().string(containsString("/api/catalog/services")))
				.andExpect(jsonPath("$.tags.length()").value(9))
				.andExpect(jsonPath("$.tags[0].name").value("Producciones"))
				.andExpect(jsonPath("$.tags[8].name").value("Kafka Admin"));
		this.mockMvc.perform(get("/swagger-ui.html"))
				.andExpect(status().is3xxRedirection())
				.andExpect(header().string(HttpHeaders.LOCATION, containsString("swagger-ui/index.html")));
		this.mockMvc.perform(get("/swagger-ui/index.html"))
				.andExpect(status().isOk());
		this.mockMvc.perform(get("/swagger-ui/swagger-initializer.js"))
				.andExpect(status().isOk())
				.andExpect(content().string(containsString("swagger-config")));
	}

	@Test
	void rejectsWriteMethodsToApiDocsWithoutAuthentication() throws Exception {
		this.mockMvc.perform(post("/v3/api-docs")).andExpect(status().isUnauthorized());
	}

	@Test
	void allowsAuthenticatedApiDocs() throws Exception {
		String token = ISSUER.sign(ISSUER.validClaims());
		this.mockMvc.perform(get("/v3/api-docs").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isOk())
				.andExpect(content().string(containsString("openapi")))
				.andExpect(content().string(containsString("EventoMax BFF API")));
	}

	@Test
	void allowsAuthenticatedSwaggerUi() throws Exception {
		String token = ISSUER.sign(ISSUER.validClaims());
		this.mockMvc.perform(get("/swagger-ui.html").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().is3xxRedirection())
				.andExpect(header().string(HttpHeaders.LOCATION, containsString("swagger-ui/index.html")));
	}

	@Test
	void allowsAuthenticatedSwaggerUiIndex() throws Exception {
		String token = ISSUER.sign(ISSUER.validClaims());
		this.mockMvc.perform(get("/swagger-ui/index.html").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isOk());
	}

	@Test
	void rejectsMissingExpiration() throws Exception {
		assertRejected(ISSUER.sign(ISSUER.validClaims().expirationTime(null)));
	}

	@ParameterizedTest
	@MethodSource("malformedRoles")
	void rejectsMalformedRoleClaimsWithoutServerError(Object roles) throws Exception {
		String token = ISSUER.sign(ISSUER.validClaims("access_as_user").claim("roles", roles));
		assertForbidden("POST", "/api/catalog/services", token);
	}

	static Stream<Arguments> malformedRoles() {
		return Stream.of(Arguments.of("Admin"), Arguments.of(42),
				Arguments.of(java.util.List.of("Admin", 42)), Arguments.of(Map.of("role", "Admin")));
	}

	@ParameterizedTest
	@MethodSource("malformedScopes")
	void rejectsMalformedScopeClaimsWithoutServerError(Object scope) throws Exception {
		String token = ISSUER.sign(ISSUER.validClaims(null, "Admin").claim("scp", scope));
		assertForbidden("GET", "/api/catalog/services", token);
	}

	static Stream<Arguments> malformedScopes() {
		return Stream.of(Arguments.of(42), Arguments.of(java.util.List.of("access_as_user", 42)),
				Arguments.of(Map.of("scope", "access_as_user")));
	}

	@Test
	void preservesFormEncodedPutBody() throws Exception {
		byte[] body = "name=evento+uno&name=evento%2Bdos&rate=10".getBytes(StandardCharsets.UTF_8);
		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Admin"));
		this.mockMvc.perform(request(HttpMethod.PUT, "/api/catalog/services/42")
				.contentType("application/x-www-form-urlencoded").content(body)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)).andExpect(status().isOk());
		assertThat(CATALOG.requests()).hasSize(1);
		assertThat(CATALOG.requests().getFirst().body()).isEqualTo(body);
	}

	@Test
	void preservesCatalogValidationError() throws Exception {
		byte[] body = "{\"error\":\"invalid rate\"}".getBytes(StandardCharsets.UTF_8);
		CATALOG.respond(400, body, Map.of("Content-Type", "application/json"));
		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Admin"));
		this.mockMvc.perform(post("/api/catalog/services")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isBadRequest()).andExpect(content().bytes(body))
				.andExpect(header().string(HttpHeaders.CONTENT_TYPE, "application/json"));
	}

	@Test
	void adminCanForwardPutEquipmentPreservingHeadersBodyAndTraces() throws Exception {
		String traceId = "trace-equip-123";
		String correlationId = "corr-equip-456";
		byte[] requestBody = "{\"name\":\"Foco LED 100W\",\"description\":\"Iluminacion\",\"active\":true,\"availableQty\":12}"
				.getBytes(StandardCharsets.UTF_8);
		byte[] responseBody = "{\"id\":42,\"name\":\"Foco LED 100W\",\"description\":\"Iluminacion\",\"active\":true,\"availableQty\":12,\"reservedQty\":0}"
				.getBytes(StandardCharsets.UTF_8);

		CATALOG.respond(200, responseBody, Map.of(
				"Content-Type", "application/json",
				"X-Trace-Id", traceId,
				"X-Correlation-Id", correlationId));

		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Admin"));
		this.mockMvc.perform(request(HttpMethod.PUT, "/api/catalog/equipment/42")
				.contentType("application/json")
				.content(requestBody)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
				.header("X-Trace-Id", traceId)
				.header("X-Correlation-Id", correlationId))
				.andExpect(status().isOk())
				.andExpect(content().bytes(responseBody))
				.andExpect(header().string(HttpHeaders.CONTENT_TYPE, "application/json"))
				.andExpect(header().string("X-Trace-Id", traceId))
				.andExpect(header().string("X-Correlation-Id", correlationId));

		assertThat(CATALOG.requests()).hasSize(1);
		var captured = CATALOG.requests().getFirst();
		assertThat(captured.method()).isEqualTo("PUT");
		assertThat(captured.path()).isEqualTo("/api/catalog/equipment/42");
		assertThat(captured.headers().getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer " + token);
		assertThat(captured.headers().getFirst("X-Trace-Id")).isEqualTo(traceId);
		assertThat(captured.headers().getFirst("X-Correlation-Id")).isEqualTo(correlationId);
		assertThat(captured.body()).isEqualTo(requestBody);
	}

	@Test
	void preservesCatalogEquipmentErrorResponses() throws Exception {
		byte[] errorBody400 = "{\"error\":\"El nombre del equipo es obligatorio\"}".getBytes(StandardCharsets.UTF_8);
		CATALOG.respond(400, errorBody400, Map.of("Content-Type", "application/json"));
		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Admin"));

		this.mockMvc.perform(request(HttpMethod.PUT, "/api/catalog/equipment/42")
				.contentType("application/json")
				.content("{\"name\":\"\",\"active\":true}".getBytes(StandardCharsets.UTF_8))
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isBadRequest())
				.andExpect(content().bytes(errorBody400))
				.andExpect(header().string(HttpHeaders.CONTENT_TYPE, "application/json"));

		byte[] errorBody404 = "{\"error\":\"Equipo no encontrado\"}".getBytes(StandardCharsets.UTF_8);
		CATALOG.respond(404, errorBody404, Map.of("Content-Type", "application/json"));

		this.mockMvc.perform(request(HttpMethod.PUT, "/api/catalog/equipment/999")
				.contentType("application/json")
				.content("{\"name\":\"Inexistente\",\"active\":true}".getBytes(StandardCharsets.UTF_8))
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isNotFound())
				.andExpect(content().bytes(errorBody404));
	}

	@Test
	void anonymousCannotPutEquipment() throws Exception {
		this.mockMvc.perform(request(HttpMethod.PUT, "/api/catalog/equipment/42")
				.contentType("application/json")
				.content("{\"name\":\"Test\",\"active\":true}".getBytes(StandardCharsets.UTF_8)))
				.andExpect(status().isUnauthorized());
		assertThat(CATALOG.requests()).isEmpty();
	}

	@Test
	void nonAdminCannotPutEquipment() throws Exception {
		String producerToken = ISSUER.sign(ISSUER.validClaims("access_as_user", "Productor"));
		this.mockMvc.perform(request(HttpMethod.PUT, "/api/catalog/equipment/42")
				.contentType("application/json")
				.content("{\"name\":\"Test\",\"active\":true}".getBytes(StandardCharsets.UTF_8))
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + producerToken))
				.andExpect(status().isForbidden());

		String adminWithoutScope = ISSUER.sign(ISSUER.validClaims(null, "Admin"));
		this.mockMvc.perform(request(HttpMethod.PUT, "/api/catalog/equipment/42")
				.contentType("application/json")
				.content("{\"name\":\"Test\",\"active\":true}".getBytes(StandardCharsets.UTF_8))
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + adminWithoutScope))
				.andExpect(status().isForbidden());
		assertThat(CATALOG.requests()).isEmpty();
	}

	@Test
	void propagatesTraceAndCorrelationHeaders() throws Exception {
		String traceId = "trace-emx96-test-123";
		String correlationId = "corr-emx96-test-456";
		REPORT.respond(200, "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8),
				Map.of("Content-Type", "application/json", "X-Trace-Id", traceId, "X-Correlation-Id", correlationId));

		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Admin"));
		this.mockMvc.perform(get("/api/report/kpis")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
				.header("X-Trace-Id", traceId)
				.header("X-Correlation-Id", correlationId))
				.andExpect(status().isOk())
				.andExpect(header().string("X-Trace-Id", traceId))
				.andExpect(header().string("X-Correlation-Id", correlationId));

		assertThat(REPORT.requests()).hasSize(1);
		var captured = REPORT.requests().getFirst();
		assertThat(captured.headers().getFirst("X-Trace-Id")).isEqualTo(traceId);
		assertThat(captured.headers().getFirst("X-Correlation-Id")).isEqualTo(correlationId);
	}

	@Test
	void propagatesTraceAndCorrelationHeadersOnAudit() throws Exception {
		String traceId = "trace-audit-999";
		String correlationId = "corr-audit-888";
		AUDIT.respond(200, "[]".getBytes(StandardCharsets.UTF_8),
				Map.of("Content-Type", "application/json", "X-Trace-Id", traceId, "X-Correlation-Id", correlationId));

		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Auditor"));
		this.mockMvc.perform(get("/api/audit/timeline")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
				.header("X-Trace-Id", traceId)
				.header("X-Correlation-Id", correlationId))
				.andExpect(status().isOk())
				.andExpect(header().string("X-Trace-Id", traceId))
				.andExpect(header().string("X-Correlation-Id", correlationId));

		assertThat(AUDIT.requests()).hasSize(1);
		var captured = AUDIT.requests().getFirst();
		assertThat(captured.headers().getFirst("X-Trace-Id")).isEqualTo(traceId);
		assertThat(captured.headers().getFirst("X-Correlation-Id")).isEqualTo(correlationId);
	}

	@Test
	void preservesReportAndAuditQueryParameters() throws Exception {
		String reportQuery = "range=last7d&extra=value%201";
		String tokenAdmin = ISSUER.sign(ISSUER.validClaims("access_as_user", "Admin"));
		this.mockMvc.perform(get(URI.create("/api/report/kpis?" + reportQuery))
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenAdmin)).andExpect(status().isOk());

		assertThat(REPORT.requests()).hasSize(1);
		assertThat(REPORT.requests().getFirst().query()).isEqualTo(reportQuery);

		String auditQuery = "type=ProductionCreated&page=0&size=200";
		String tokenAuditor = ISSUER.sign(ISSUER.validClaims("access_as_user", "Auditor"));
		this.mockMvc.perform(get(URI.create("/api/audit/timeline?" + auditQuery))
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenAuditor)).andExpect(status().isOk());

		assertThat(AUDIT.requests()).hasSize(1);
		assertThat(AUDIT.requests().getFirst().query()).isEqualTo(auditQuery);
	}

	@ParameterizedTest
	@CsvSource(textBlock = """
			POST,   /api/report/kpis
			PUT,    /api/report/kpis
			DELETE, /api/report/kpis
			HEAD,   /api/report/kpis
			POST,   /api/report/top-services
			PUT,    /api/report/top-services
			DELETE, /api/report/top-services
			HEAD,   /api/report/top-services
			POST,   /api/audit/timeline
			PUT,    /api/audit/timeline
			DELETE, /api/audit/timeline
			HEAD,   /api/audit/timeline
			""")
	void rejectsUnapprovedMethodsOnReportAndAuditRoutes(String method, String path) throws Exception {
		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Admin", "Auditor"));
		this.mockMvc.perform(request(HttpMethod.valueOf(method), path)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isForbidden());
		assertThat(downstreamRequestCount()).isZero();
	}

	@Test
	void validatesHeadAndMethodAuthorizationOnReportAndAudit() throws Exception {
		String tokenProductor = ISSUER.sign(ISSUER.validClaims("access_as_user", "Productor"));
		String tokenAdmin = ISSUER.sign(ISSUER.validClaims("access_as_user", "Admin"));
		String tokenAuditor = ISSUER.sign(ISSUER.validClaims("access_as_user", "Auditor"));

		// 1. HEAD /api/audit/timeline con Productor autenticado y scope válido -> 403
		this.mockMvc.perform(request(HttpMethod.HEAD, "/api/audit/timeline")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenProductor))
				.andExpect(status().isForbidden());

		// 2. HEAD /api/report/kpis con Productor autenticado y scope válido -> 403
		this.mockMvc.perform(request(HttpMethod.HEAD, "/api/report/kpis")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenProductor))
				.andExpect(status().isForbidden());

		// 3. HEAD de las mismas rutas con Admin -> 403 (bloqueado por denyAll para métodos no-GET)
		this.mockMvc.perform(request(HttpMethod.HEAD, "/api/audit/timeline")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenAdmin))
				.andExpect(status().isForbidden());
		this.mockMvc.perform(request(HttpMethod.HEAD, "/api/report/kpis")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenAdmin))
				.andExpect(status().isForbidden());

		// 4. GET sin token -> 401
		this.mockMvc.perform(get("/api/report/kpis"))
				.andExpect(status().isUnauthorized());
		this.mockMvc.perform(get("/api/audit/timeline"))
				.andExpect(status().isUnauthorized());

		// 5. GET con rol incorrecto -> 403
		this.mockMvc.perform(get("/api/report/kpis")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenProductor))
				.andExpect(status().isForbidden());
		this.mockMvc.perform(get("/api/audit/timeline")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenProductor))
				.andExpect(status().isForbidden());

		// 6. GET con rol correcto -> 200
		REPORT.respond(200, "{\"kpis\":\"ok\"}".getBytes(StandardCharsets.UTF_8), Map.of("Content-Type", "application/json"));
		this.mockMvc.perform(get("/api/report/kpis")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenAdmin))
				.andExpect(status().isOk());

		AUDIT.respond(200, "[]".getBytes(StandardCharsets.UTF_8), Map.of("Content-Type", "application/json"));
		this.mockMvc.perform(get("/api/audit/timeline")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenAdmin))
				.andExpect(status().isOk());
		this.mockMvc.perform(get("/api/audit/timeline")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenAuditor))
				.andExpect(status().isOk());

		// 7. CORS OPTIONS sigue permitido sin autenticación
		this.mockMvc.perform(request(HttpMethod.OPTIONS, "/api/report/kpis")
				.header(HttpHeaders.ORIGIN, "http://localhost:4200")
				.header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
				.header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "authorization,content-type"))
				.andExpect(status().is2xxSuccessful());
		this.mockMvc.perform(request(HttpMethod.OPTIONS, "/api/audit/timeline")
				.header(HttpHeaders.ORIGIN, "http://localhost:4200")
				.header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
				.header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "authorization,content-type"))
				.andExpect(status().is2xxSuccessful());
	}

	@Test
	void preservesReportDownstreamErrors() throws Exception {
		byte[] problemBody = "{\"type\":\"about:blank\",\"title\":\"Bad Request\",\"status\":400}".getBytes(StandardCharsets.UTF_8);
		REPORT.respond(400, problemBody, Map.of("Content-Type", "application/problem+json"));
		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Admin"));
		this.mockMvc.perform(get("/api/report/kpis?range=invalid")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isBadRequest())
				.andExpect(content().bytes(problemBody))
				.andExpect(header().string(HttpHeaders.CONTENT_TYPE, "application/problem+json"));
	}

	@Test
	void preservesAuditDownstreamInternalError() throws Exception {
		byte[] errorBody = "{\"error\":\"database down\"}".getBytes(StandardCharsets.UTF_8);
		AUDIT.respond(500, errorBody, Map.of("Content-Type", "application/json"));
		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Auditor"));
		this.mockMvc.perform(get("/api/audit/timeline")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isInternalServerError())
				.andExpect(content().bytes(errorBody))
				.andExpect(header().string(HttpHeaders.CONTENT_TYPE, "application/json"));
	}

	@Test
	void organizerCanAccessOwnProductionReservations() throws Exception {
		PRODUCTIONS.respond(200, "{\"id\":42,\"organizerId\":\"org-alpha\"}".getBytes(StandardCharsets.UTF_8),
				Map.of("Content-Type", "application/json"));
		byte[] reservationsJson = "[{\"reservationId\":1,\"equipmentId\":10,\"quantity\":2,\"status\":\"RESERVED\"}]"
				.getBytes(StandardCharsets.UTF_8);
		CATALOG.respond(200, reservationsJson, Map.of("Content-Type", "application/json"));

		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Organizador")
				.claim("tid", "tenant-alpha").claim("oid", "org-alpha"));

		this.mockMvc.perform(get("/api/catalog/reservations/production/42")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isOk())
				.andExpect(content().bytes(reservationsJson));

		assertThat(PRODUCTIONS.requests()).hasSize(1);
		assertThat(PRODUCTIONS.requests().get(0).path()).isEqualTo("/api/productions/42");
		assertThat(CATALOG.requests()).hasSize(1);
		assertThat(CATALOG.requests().get(0).path()).isEqualTo("/api/catalog/reservations/production/42");
	}

	@Test
	void organizerDeniedAccessToOtherOrganizerProductionReservations() throws Exception {
		PRODUCTIONS.respond(403, "{\"message\":\"Forbidden\"}".getBytes(StandardCharsets.UTF_8),
				Map.of("Content-Type", "application/json"));

		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Organizador")
				.claim("tid", "tenant-alpha").claim("oid", "org-alpha"));

		this.mockMvc.perform(get("/api/catalog/reservations/production/99")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isForbidden());

		assertThat(PRODUCTIONS.requests()).hasSize(1);
		assertThat(PRODUCTIONS.requests().get(0).path()).isEqualTo("/api/productions/99");
		assertThat(CATALOG.requests()).isEmpty();
	}

	@Test
	void organizerGets404WhenProductionDoesNotExist() throws Exception {
		PRODUCTIONS.respond(404, "{\"message\":\"Not Found\"}".getBytes(StandardCharsets.UTF_8),
				Map.of("Content-Type", "application/json"));

		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Organizador"));

		this.mockMvc.perform(get("/api/catalog/reservations/production/999")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isNotFound());

		assertThat(CATALOG.requests()).isEmpty();
	}

	@Test
	void adminAndProducerBypassOwnershipCheck() throws Exception {
		byte[] reservationsJson = "[{\"reservationId\":2}]".getBytes(StandardCharsets.UTF_8);
		CATALOG.respond(200, reservationsJson, Map.of("Content-Type", "application/json"));

		String adminToken = ISSUER.sign(ISSUER.validClaims("access_as_user", "Admin"));
		this.mockMvc.perform(get("/api/catalog/reservations/production/55")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
				.andExpect(status().isOk())
				.andExpect(content().bytes(reservationsJson));

		assertThat(PRODUCTIONS.requests()).isEmpty();

		String producerToken = ISSUER.sign(ISSUER.validClaims("access_as_user", "Productor"));
		this.mockMvc.perform(get("/api/catalog/reservations/production/55")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + producerToken))
				.andExpect(status().isOk());

		assertThat(PRODUCTIONS.requests()).isEmpty();
	}

	@Test
	void anonymousCannotAccessReservations() throws Exception {
		this.mockMvc.perform(get("/api/catalog/reservations/production/42"))
				.andExpect(status().isUnauthorized());
	}

	@Test
	void auditorCannotAccessReservations() throws Exception {
		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Auditor"));
		this.mockMvc.perform(get("/api/catalog/reservations/production/42")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isForbidden());
	}

	@Test
	void adminCanAccessKafkaAdminTopics() throws Exception {
		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Admin"));
		this.mockMvc.perform(get("/api/kafka-admin/topics")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isOk());
	}

	@Test
	void adminCanUpdateKafkaAdminTopicConfigsAndPartitions() throws Exception {
		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Admin"));
		this.mockMvc.perform(request(HttpMethod.PUT, "/api/kafka-admin/topics/demo.topic/configs")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
				.header(HttpHeaders.CONTENT_TYPE, "application/json")
				.content("{\"configs\":{\"retention.ms\":\"86400000\"}}"))
				.andExpect(status().isOk());

		this.mockMvc.perform(request(HttpMethod.PUT, "/api/kafka-admin/topics/demo.topic/partitions")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
				.header(HttpHeaders.CONTENT_TYPE, "application/json")
				.content("{\"totalPartitions\":6}"))
				.andExpect(status().isOk());

		assertThat(PRODUCTIONS.requests()).hasSize(2);
	}

	@Test
	void adminCanAccessAndDeleteKafkaConsumerGroups() throws Exception {
		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", "Admin"));
		this.mockMvc.perform(get("/api/kafka-admin/consumer-groups")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isOk());

		this.mockMvc.perform(request(HttpMethod.DELETE, "/api/kafka-admin/consumer-groups/demo-group")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isOk());

		assertThat(PRODUCTIONS.requests()).hasSize(2);
	}

	@ParameterizedTest
	@ValueSource(strings = { "Productor", "Organizador", "Auditor" })
	void nonAdminForbiddenKafkaAdmin(String role) throws Exception {
		String token = ISSUER.sign(ISSUER.validClaims("access_as_user", role));
		this.mockMvc.perform(get("/api/kafka-admin/topics")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isForbidden());
	}

	@Test
	void anonymousForbiddenKafkaAdmin() throws Exception {
		this.mockMvc.perform(get("/api/kafka-admin/topics"))
				.andExpect(status().isUnauthorized());
	}

	@Test
	void preservesRepublishConflictAndServiceNotFoundFromDownstreams() throws Exception {
		byte[] conflictBody = "{\"status\":409,\"message\":\"Solo se puede republicar en estado CERRADO\"}".getBytes(StandardCharsets.UTF_8);
		PRODUCTIONS.respond(409, conflictBody, Map.of("Content-Type", "application/json"));
		String producerToken = ISSUER.sign(ISSUER.validClaims("access_as_user", "Productor"));

		this.mockMvc.perform(post("/api/productions/42/quote-command/republish")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + producerToken))
				.andExpect(status().isConflict())
				.andExpect(content().bytes(conflictBody));

		byte[] notFoundBody = "{\"status\":404,\"message\":\"Servicio no encontrado\"}".getBytes(StandardCharsets.UTF_8);
		CATALOG.respond(404, notFoundBody, Map.of("Content-Type", "application/json"));

		this.mockMvc.perform(get("/api/catalog/services/999")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + producerToken))
				.andExpect(status().isNotFound())
				.andExpect(content().bytes(notFoundBody));
	}

	@Test
	void adminCanPreviewAndApplyKafkaOffsetResetPreservingRequestAndResponse() throws Exception {
		String adminToken = ISSUER.sign(ISSUER.validClaims("access_as_user", "Admin"));
		String previewReq = "{\"topic\":\"productions.events\",\"partitions\":[0,1],\"strategy\":\"EARLIEST\"}";
		byte[] previewRes = "{\"groupId\":\"eft-demo-replay\",\"topic\":\"productions.events\",\"strategy\":\"EARLIEST\",\"dryRun\":true,\"applied\":false,\"status\":\"PREVIEW\",\"groupState\":\"STABLE\"}".getBytes(StandardCharsets.UTF_8);
		PRODUCTIONS.respond(200, previewRes, Map.of("Content-Type", "application/json"));

		this.mockMvc.perform(post("/api/kafka-admin/consumer-groups/eft-demo-replay/offsets/reset")
						.header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
						.header(HttpHeaders.CONTENT_TYPE, "application/json")
						.content(previewReq))
				.andExpect(status().isOk())
				.andExpect(header().string(HttpHeaders.CONTENT_TYPE, containsString("application/json")))
				.andExpect(content().bytes(previewRes));

		String applyReq = "{\"topic\":\"productions.events\",\"partitions\":[0,1],\"strategy\":\"EARLIEST\",\"dryRun\":false,\"confirm\":true}";
		byte[] applyRes = "{\"groupId\":\"eft-demo-replay\",\"topic\":\"productions.events\",\"strategy\":\"EARLIEST\",\"dryRun\":false,\"applied\":true,\"status\":\"RESET_APPLIED\",\"groupState\":\"EMPTY\"}".getBytes(StandardCharsets.UTF_8);
		PRODUCTIONS.respond(200, applyRes, Map.of("Content-Type", "application/json"));

		this.mockMvc.perform(post("/api/kafka-admin/consumer-groups/eft-demo-replay/offsets/reset")
						.header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
						.header(HttpHeaders.CONTENT_TYPE, "application/json")
						.content(applyReq))
				.andExpect(status().isOk())
				.andExpect(content().bytes(applyRes));

		assertThat(PRODUCTIONS.requests()).hasSize(2);
		var firstCaptured = PRODUCTIONS.requests().get(0);
		assertThat(firstCaptured.method()).isEqualTo("POST");
		assertThat(firstCaptured.path()).isEqualTo("/api/kafka-admin/consumer-groups/eft-demo-replay/offsets/reset");
		assertThat(firstCaptured.headers().getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer " + adminToken);
		assertThat(new String(firstCaptured.body(), StandardCharsets.UTF_8)).isEqualTo(previewReq);
		assertThat(new String(PRODUCTIONS.requests().get(1).body(), StandardCharsets.UTF_8)).isEqualTo(applyReq);
	}

	@Test
	void preservesKafkaOffsetResetErrorsFromDownstream() throws Exception {
		String adminToken = ISSUER.sign(ISSUER.validClaims("access_as_user", "Admin"));
		String requestBody = "{\"topic\":\"productions.events\",\"partitions\":[0],\"strategy\":\"EARLIEST\",\"dryRun\":false,\"confirm\":true}";

		byte[] badRequestBody = "{\"error\":\"Para aplicar el reset de offsets debe confirmar explícitamente\"}".getBytes(StandardCharsets.UTF_8);
		PRODUCTIONS.respond(400, badRequestBody, Map.of("Content-Type", "application/json"));
		this.mockMvc.perform(post("/api/kafka-admin/consumer-groups/eft-demo-replay/offsets/reset")
						.header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
						.header(HttpHeaders.CONTENT_TYPE, "application/json")
						.content(requestBody))
				.andExpect(status().isBadRequest())
				.andExpect(content().bytes(badRequestBody));

		byte[] conflictBody = "{\"error\":\"El grupo no está EMPTY\"}".getBytes(StandardCharsets.UTF_8);
		PRODUCTIONS.respond(409, conflictBody, Map.of("Content-Type", "application/json"));
		this.mockMvc.perform(post("/api/kafka-admin/consumer-groups/eft-demo-replay/offsets/reset")
						.header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
						.header(HttpHeaders.CONTENT_TYPE, "application/json")
						.content(requestBody))
				.andExpect(status().isConflict())
				.andExpect(content().bytes(conflictBody));

		byte[] forbiddenBody = "{\"error\":\"El grupo de consumidores está protegido\"}".getBytes(StandardCharsets.UTF_8);
		PRODUCTIONS.respond(403, forbiddenBody, Map.of("Content-Type", "application/json"));
		this.mockMvc.perform(post("/api/kafka-admin/consumer-groups/report-group/offsets/reset")
						.header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
						.header(HttpHeaders.CONTENT_TYPE, "application/json")
						.content(requestBody))
				.andExpect(status().isForbidden())
				.andExpect(content().bytes(forbiddenBody));

		byte[] timeoutBody = "{\"error\":\"Timeout al consultar grupo de consumidores en Kafka\"}".getBytes(StandardCharsets.UTF_8);
		PRODUCTIONS.respond(504, timeoutBody, Map.of("Content-Type", "application/json"));
		this.mockMvc.perform(post("/api/kafka-admin/consumer-groups/eft-demo-replay/offsets/reset")
						.header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
						.header(HttpHeaders.CONTENT_TYPE, "application/json")
						.content(requestBody))
				.andExpect(status().isGatewayTimeout())
				.andExpect(content().bytes(timeoutBody));
	}

	@Test
	void rejectsUnauthorizedAndForbiddenKafkaOffsetReset() throws Exception {
		String requestBody = "{\"topic\":\"productions.events\",\"partitions\":[0],\"strategy\":\"EARLIEST\"}";

		this.mockMvc.perform(post("/api/kafka-admin/consumer-groups/eft-demo-replay/offsets/reset")
						.header(HttpHeaders.CONTENT_TYPE, "application/json")
						.content(requestBody))
				.andExpect(status().isUnauthorized());

		String invalidToken = ISSUER.signWithUntrustedKey(ISSUER.validClaims("access_as_user", "Admin"));
		this.mockMvc.perform(post("/api/kafka-admin/consumer-groups/eft-demo-replay/offsets/reset")
						.header(HttpHeaders.AUTHORIZATION, "Bearer " + invalidToken)
						.header(HttpHeaders.CONTENT_TYPE, "application/json")
						.content(requestBody))
				.andExpect(status().isUnauthorized());

		for (String role : List.of("Productor", "Organizador", "Auditor")) {
			String roleToken = ISSUER.sign(ISSUER.validClaims("access_as_user", role));
			this.mockMvc.perform(post("/api/kafka-admin/consumer-groups/eft-demo-replay/offsets/reset")
							.header(HttpHeaders.AUTHORIZATION, "Bearer " + roleToken)
							.header(HttpHeaders.CONTENT_TYPE, "application/json")
							.content(requestBody))
					.andExpect(status().isForbidden());
		}

		String wrongScopeToken = ISSUER.sign(ISSUER.validClaims("other_scope", "Admin"));
		this.mockMvc.perform(post("/api/kafka-admin/consumer-groups/eft-demo-replay/offsets/reset")
						.header(HttpHeaders.AUTHORIZATION, "Bearer " + wrongScopeToken)
						.header(HttpHeaders.CONTENT_TYPE, "application/json")
						.content(requestBody))
				.andExpect(status().isForbidden());

		assertThat(PRODUCTIONS.requests()).isEmpty();
	}

	@Test
	void openApiDocumentsKafkaOffsetResetEndpoint() throws Exception {
		this.mockMvc.perform(get("/v3/api-docs"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.paths['/api/kafka-admin/consumer-groups/{groupId}/offsets/reset'].post.summary")
						.value("Resetear offsets de consumer group en Kafka"));
	}

	@RestController
	static class TestEndpoint {

		@RequestMapping(path = "/test/protected", method = { RequestMethod.GET, RequestMethod.POST })
		String protectedEndpoint() {
			return "authenticated";
		}

	}

}
