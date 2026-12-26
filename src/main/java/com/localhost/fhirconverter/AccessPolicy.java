package com.localhost.fhirconverter;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Who may touch the FHIR store, which is accessed with the server's service account.
 * Every setting is empty by default, and an empty setting allows nothing.
 */
@Component
public class AccessPolicy {
    private static final Set<String> ISSUERS = Set.of("https://accounts.google.com", "accounts.google.com");
    private static final Set<String> READABLE = Set.of("Conditions", "AllergyIntolerances");

    private final String project, region, dataset, store, clientId;
    private final Set<String> patients, writers;
    private final NimbusJwtDecoder decoder;
    private final RateLimiter limiter;
    private final int readsPerDay, writesPerDay;

    public AccessPolicy(
            @Value("${access.project}") String project,
            @Value("${access.region}") String region,
            @Value("${access.dataset}") String dataset,
            @Value("${access.store}") String store,
            @Value("${access.patients}") String patients,
            @Value("${access.writers}") String writers,
            @Value("${access.client-id}") String clientId,
            @Value("${access.jwk-set-uri}") String jwkSetUri,
            @Value("${limits.fhir-reads-per-day}") int readsPerDay,
            @Value("${limits.fhir-writes-per-day}") int writesPerDay,
            RateLimiter limiter) {
        this.project = project.trim();
        this.region = region.trim();
        this.dataset = dataset.trim();
        this.store = store.trim();
        this.clientId = clientId.trim();
        this.patients = list(patients, false);
        this.writers = list(writers, true);
        this.decoder = NimbusJwtDecoder.withJwkSetUri(jwkSetUri).build();
        this.decoder.setJwtValidator(new JwtTimestampValidator());
        this.readsPerDay = readsPerDay;
        this.writesPerDay = writesPerDay;
        this.limiter = limiter;
    }

    private static Set<String> list(String csv, boolean lowerCase) {
        return Arrays.stream(csv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(s -> lowerCase ? s.toLowerCase() : s)
                .collect(Collectors.toSet());
    }

    /** Public read of an approved synthetic patient in the demo store. */
    public void requireDemoRead(String projectId, String regionName, String datasetName, String storeName,
            String patientId, String resource) {
        requireDemoStore(projectId, regionName, datasetName, storeName);
        requireDemoPatient(patientId);
        if (resource == null || !READABLE.contains(resource)) {
            throw forbidden("Resource type not allowed");
        }
        requireQuota("fhir-read", readsPerDay);
    }

    public void requireDemoStore(String projectId, String regionName, String datasetName, String storeName) {
        if (!matches(project, projectId) || !matches(region, regionName)
                || !matches(dataset, datasetName) || !matches(store, storeName)) {
            throw forbidden("Only the demo FHIR store is available");
        }
    }

    public void requireDemoPatient(String patientId) {
        if (patientId == null || !patients.contains(patientId)) {
            throw forbidden("Only approved demo patients are available");
        }
    }

    /** A valid Google ID token, issued to this app, for an approved account. */
    public void requireWriter(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            throw unauthorized("Sign in with Google to make changes");
        }
        Jwt jwt;
        try {
            jwt = decoder.decode(authorization.substring(7).trim()); // signature and time window
        } catch (JwtException e) {
            throw unauthorized("Invalid or expired token");
        }
        String issuer = jwt.getClaimAsString("iss");
        List<String> audience = jwt.getAudience();
        if (jwt.getExpiresAt() == null || issuer == null || !ISSUERS.contains(issuer)
                || clientId.isEmpty() || audience == null || !audience.contains(clientId)) {
            throw unauthorized("Invalid or expired token");
        }
        String email = jwt.getClaimAsString("email");
        if (!"true".equals(String.valueOf(jwt.getClaims().get("email_verified")))
                || email == null || !writers.contains(email.toLowerCase())) {
            throw forbidden("This account is not approved to make changes");
        }
        requireQuota("fhir-write", writesPerDay);
    }

    private void requireQuota(String name, int perDay) {
        if (!limiter.allow(name, perDay, 86_400_000L)) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Daily demo limit reached");
        }
    }

    private static boolean matches(String allowed, String given) {
        return !allowed.isEmpty() && allowed.equals(given);
    }

    private static ResponseStatusException forbidden(String why) {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, why);
    }

    private static ResponseStatusException unauthorized(String why) {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, why);
    }
}
