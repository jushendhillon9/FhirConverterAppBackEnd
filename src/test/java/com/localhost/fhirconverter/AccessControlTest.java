package com.localhost.fhirconverter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = FileTypeChecker.class)
class AccessControlTest {
    static final RSAKey KEY = newKey();
    static final RSAKey OTHER_KEY = newKey();

    @MockBean FhirUploadService upload;
    @MockBean CreateConditionLogic conditions;
    @MockBean CreateMedicationLogic medications;
    @LocalServerPort int port;
    int client;

    static RSAKey newKey() {
        try {
            return new RSAKeyGenerator(2048).keyID("k1").generate();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) throws IOException {
        HttpServer jwks = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] body = new JWKSet(KEY.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
        jwks.createContext("/certs", x -> {
            x.getResponseHeaders().add("Content-Type", "application/json");
            x.sendResponseHeaders(200, body.length);
            x.getResponseBody().write(body);
            x.close();
        });
        jwks.start();
        r.add("access.jwk-set-uri", () -> "http://127.0.0.1:" + jwks.getAddress().getPort() + "/certs");
        r.add("access.project", () -> "demo-project");
        r.add("access.region", () -> "us-west2");
        r.add("access.dataset", () -> "demo-dataset");
        r.add("access.store", () -> "demo-store");
        r.add("access.patients", () -> "p-1,p-2");
        r.add("access.writers", () -> "owner@example.com");
        r.add("access.client-id", () -> "client-123");
        r.add("access.allowed-origins", () -> "https://app.example");
        r.add("limits.requests-per-minute", () -> "20");
    }

    @BeforeEach
    void freshClient() {
        client++;
        clearInvocations(upload, conditions, medications);
    }

    // ---- reads ----

    Map<String, String> read() {
        return new LinkedHashMap<>(Map.of("projectId", "demo-project", "region", "us-west2", "datasetName",
                "demo-dataset", "fhirStoreName", "demo-store", "patientId", "p-1", "requestedResource", "Conditions"));
    }

    @Test
    void approvedDemoReadPassesThePolicy() throws Exception {
        // No Google key in tests, so a request that clears the policy fails later with 500.
        assertEquals(500, post("/api/get-conditions", null, read()).statusCode());
    }

    @Test
    void readsOutsideTheAllowlistAreForbidden() throws Exception {
        for (String[] change : new String[][] {
                {"projectId", "other"}, {"region", "us-central1"}, {"datasetName", "other"}, {"fhirStoreName", "other"},
                {"patientId", "p-3"}, {"patientId", "p-1&_count=1000"}, {"patientId", "p-1,p-3"}, {"patientId", ""},
                {"requestedResource", "Observation"}, {"projectId", "demo-project/../x"}}) {
            Map<String, String> form = read();
            form.put(change[0], change[1]);
            assertEquals(403, post("/api/get-conditions", null, form).statusCode(), change[0] + "=" + change[1]);
        }
        Map<String, String> missing = read();
        missing.remove("patientId");
        assertEquals(403, post("/api/get-conditions", token(claims()), missing).statusCode());
    }

    // ---- writes ----

    Map<String, String> write() {
        Map<String, String> form = read();
        form.remove("requestedResource");
        form.putAll(Map.of("clinicalStatus", "active", "verificationStatus", "confirmed", "code", "x",
                "description", "x", "medicationName", "x", "medicationCode", "1", "storeName", "demo-store"));
        return form;
    }

    static final List<String> WRITES = List.of("/api/create-condition", "/api/create-medication", "/api/upload-fhir-bundle");

    void assertRejected(String bearer, int status) throws Exception {
        for (String path : WRITES) {
            client++;
            assertEquals(status, post(path, bearer, write()).statusCode(), path);
        }
        verifyNoInteractions(upload, conditions, medications);
    }

    @Test
    void unauthenticatedWritesAreRejected() throws Exception {
        assertRejected(null, 401);
    }

    @Test
    void invalidTokensAreRejected() throws Exception {
        assertRejected("not-a-token", 401);
        assertRejected(sign(OTHER_KEY, claims().build()), 401); // bad signature
        assertRejected(new PlainJWT(claims().build()).serialize(), 401); // alg=none
        SignedJWT hmac = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims().build());
        hmac.sign(new MACSigner(new byte[32]));
        assertRejected(hmac.serialize(), 401);
        assertRejected(token(claims().issuer("https://evil.example")), 401);
        assertRejected(token(claims().audience("someone-else")), 401);
        assertRejected(token(claims().expirationTime(new Date(System.currentTimeMillis() - 3_600_000))), 401);
        assertRejected(token(claims().expirationTime(null)), 401);
        assertRejected(token(claims().notBeforeTime(new Date(System.currentTimeMillis() + 3_600_000))), 401);
    }

    @Test
    void unapprovedAccountsAreForbidden() throws Exception {
        assertRejected(token(claims().claim("email", "stranger@example.com")), 403);
        assertRejected(token(claims().claim("email_verified", false)), 403);
        assertRejected(token(claims().claim("email", null)), 403);
    }

    @Test
    void approvedAccountCanWriteOnlyToTheDemoStore() throws Exception {
        String good = token(claims());
        for (String path : WRITES) {
            assertEquals(200, post(path, good, write()).statusCode(), path);
        }
        verify(conditions).createCondition(any(), any(), any(), any(), any(), any(), any(), any(), any());
        clearInvocations(upload, conditions, medications);
        for (String path : WRITES) {
            Map<String, String> form = write();
            form.put("projectId", "other");
            assertEquals(403, post(path, good, form).statusCode(), path);
        }
        Map<String, String> otherPatient = write();
        otherPatient.put("patientId", "p-3");
        assertEquals(403, post("/api/create-condition", good, otherPatient).statusCode());
        assertEquals(403, post("/api/create-medication", good, otherPatient).statusCode());
        verifyNoInteractions(upload, conditions, medications);
    }

    // ---- CORS and limits ----

    @Test
    void onlyApprovedOriginsGetCors() throws Exception {
        HttpResponse<String> ok = preflight("https://app.example");
        assertEquals(200, ok.statusCode());
        assertEquals("https://app.example", ok.headers().firstValue("access-control-allow-origin").orElse(null));
        assertEquals(403, preflight("https://evil.example").statusCode());
    }

    @Test
    void oversizedBodiesAreRejected() throws Exception {
        assertEquals(413, send(request("/api/listBucketsAndObjects")
                .POST(HttpRequest.BodyPublishers.ofString("a".repeat(2_000_000)))).statusCode());
    }

    @Test
    void requestRateIsLimitedPerClient() throws Exception {
        int last = 0;
        for (int i = 0; i < 25; i++) {
            last = post("/api/create-condition", null, write()).statusCode();
        }
        assertEquals(429, last);
        client++;
        assertEquals(401, post("/api/create-condition", null, write()).statusCode());
    }

    // ---- helpers ----

    static JWTClaimsSet.Builder claims() {
        return new JWTClaimsSet.Builder().issuer("https://accounts.google.com").audience("client-123")
                .expirationTime(new Date(System.currentTimeMillis() + 600_000))
                .claim("email", "owner@example.com").claim("email_verified", true);
    }

    static String token(JWTClaimsSet.Builder claims) throws Exception {
        return sign(KEY, claims.build());
    }

    static String sign(RSAKey key, JWTClaimsSet claims) throws Exception {
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(), claims);
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
    }

    HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Forwarded-For", getClass().getName() + System.identityHashCode(this) + "-" + client);
    }

    HttpResponse<String> send(HttpRequest.Builder b) throws Exception {
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> preflight(String origin) throws Exception {
        // java.net.http forbids setting Origin unless allowed by a JVM flag (set in build.gradle).
        return send(request("/api/create-condition").method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .header("Origin", origin).header("Access-Control-Request-Method", "POST"));
    }

    HttpResponse<String> post(String path, String bearer, Map<String, String> form) throws Exception {
        String body = form.entrySet().stream()
                .map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        HttpRequest.Builder b = request(path).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (bearer != null) {
            b.header("Authorization", "Bearer " + bearer);
        }
        return send(b);
    }
}
