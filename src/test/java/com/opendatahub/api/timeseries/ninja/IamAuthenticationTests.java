// SPDX-FileCopyrightText: NOI Techpark <digital@noi.bz.it>
//
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.opendatahub.api.timeseries.ninja;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.PlainHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import com.opendatahub.api.timeseries.ninja.config.SecurityConfig;
import com.opendatahub.api.timeseries.ninja.utils.SecurityUtils;
import com.opendatahub.api.timeseries.ninja.utils.SecurityUtils.RoleType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

class IamAuthenticationTests {
	private static final String ISSUER = "https://account.opendatahub.testingmachine.eu";
	private static final String AUDIENCE = "odh-mobility-v2";
	private static RSAKey key;
	private static RSAKey otherKey;
	private static HttpServer server;
	private static JwtDecoder decoder;
	private static String keycloakIssuer;

	@BeforeAll
	static void setup() throws Exception {
		key = new RSAKeyGenerator(2048).keyID("key").generate();
		otherKey = new RSAKeyGenerator(2048).keyID("other").generate();
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/jwks", exchange -> {
			byte[] body = new JWKSet(key.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, body.length);
			try (var output = exchange.getResponseBody()) {
				output.write(body);
			}
		});
		// A Keycloak stand-in: OIDC discovery plus a JWK set holding the other key.
		server.createContext("/kc", exchange -> {
			String path = exchange.getRequestURI().getPath();
			String json = path.endsWith("/jwks") ? new JWKSet(otherKey.toPublicJWK()).toString()
					: "{\"issuer\":\"" + keycloakIssuer + "\",\"jwks_uri\":\"" + keycloakIssuer + "/jwks\"}";
			byte[] body = json.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, body.length);
			try (var output = exchange.getResponseBody()) {
				output.write(body);
			}
		});
		server.start();
		keycloakIssuer = "http://127.0.0.1:" + server.getAddress().getPort() + "/kc";
		decoder = new SecurityConfig().jwtDecoder("http://127.0.0.1:" + server.getAddress().getPort() + "/jwks", ISSUER, "unused", AUDIENCE, false);
		new SecurityUtils().setClientId(AUDIENCE);
	}

	@AfterAll
	static void stop() {
		if (server != null) {
			server.stop(0);
		}
	}

	private String token(RSAKey signingKey, String issuer, String audience, Instant expires, List<String> roles) throws Exception {
		JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer(issuer).audience(audience).subject("user")
				.expirationTime(Date.from(expires)).issueTime(new Date())
				.claim("resource_access", Map.of(AUDIENCE, Map.of("roles", roles))).build();
		SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID()).build(), claims);
		jwt.sign(new RSASSASigner(signingKey));
		return jwt.serialize();
	}

	@Test
	void rolesAreReadFromValidatedTokens() throws Exception {
		var auth = new JwtAuthenticationToken(decoder.decode(token(key, ISSUER, AUDIENCE, Instant.now().plusSeconds(300), List.of("BDP_A22", "ODH_ROLE_PREMIUM"))));
		assertEquals(List.of("A22", "GUEST"), SecurityUtils.getRolesFromAuthentication(auth, RoleType.OPENDATA));
		assertEquals(List.of("PREMIUM", "GUEST"), SecurityUtils.getRolesFromAuthentication(auth, RoleType.QUOTA));
		var admin = new JwtAuthenticationToken(decoder.decode(token(key, ISSUER, AUDIENCE, Instant.now().plusSeconds(300), List.of("BDP_ADMIN", "ODH_ROLE_ADMIN"))));
		assertEquals(List.of("ADMIN"), SecurityUtils.getRolesFromAuthentication(admin, RoleType.OPENDATA));
		assertEquals(List.of("ADMIN"), SecurityUtils.getRolesFromAuthentication(admin, RoleType.QUOTA));
		assertEquals(List.of("GUEST"), SecurityUtils.getRolesFromAuthentication(null, RoleType.OPENDATA));
	}

	@Test
	void rejectsInvalidTokens() throws Exception {
		String wrongIssuer = token(key, "https://wrong", AUDIENCE, Instant.now().plusSeconds(300), List.of());
		String wrongAudience = token(key, ISSUER, "odh-api-core", Instant.now().plusSeconds(300), List.of());
		String expired = token(key, ISSUER, AUDIENCE, Instant.now().minusSeconds(300), List.of());
		String wrongKey = token(otherKey, ISSUER, AUDIENCE, Instant.now().plusSeconds(300), List.of());
		for (String token : List.of(wrongIssuer, wrongAudience, expired, wrongKey)) {
			assertThrows(JwtException.class, () -> decoder.decode(token));
		}
		assertThrows(IllegalArgumentException.class, () -> new SecurityConfig().jwtDecoder("http://localhost/jwks", " ", "unused", AUDIENCE, false));
	}

	@Test
	void keycloakTokensAreAcceptedOnlyDuringTheGracePeriod() throws Exception {
		String jwks = "http://127.0.0.1:" + server.getAddress().getPort() + "/jwks";
		String keycloakToken = token(otherKey, keycloakIssuer, null, Instant.now().plusSeconds(300), List.of("BDP_A22"));
		String iamToken = token(key, ISSUER, AUDIENCE, Instant.now().plusSeconds(300), List.of("BDP_A22"));

		assertThrows(JwtException.class, () -> decoder.decode(keycloakToken));

		JwtDecoder lenient = new SecurityConfig().jwtDecoder(jwks, ISSUER, keycloakIssuer, AUDIENCE, true);
		assertEquals(keycloakIssuer, lenient.decode(keycloakToken).getIssuer().toString());
		assertEquals(ISSUER, lenient.decode(iamToken).getIssuer().toString());
		// The Keycloak key never verifies a token claiming the IAM issuer, and vice versa.
		assertThrows(JwtException.class, () -> lenient.decode(token(otherKey, ISSUER, AUDIENCE, Instant.now().plusSeconds(300), List.of())));
		assertThrows(JwtException.class, () -> lenient.decode(token(key, keycloakIssuer, null, Instant.now().plusSeconds(300), List.of())));
		assertThrows(JwtException.class, () -> lenient.decode(token(key, "https://wrong", AUDIENCE, Instant.now().plusSeconds(300), List.of())));
		assertThrows(JwtException.class, () -> lenient.decode("not.a.jwt"));
	}

	@Test
	void validatesConfigurationAndNormalizesIssuer() throws Exception {
		SecurityConfig config = new SecurityConfig();
		assertDoesNotThrow(() -> config.jwtDecoder("", "", "http://127.0.0.1:1/unreachable", AUDIENCE, false));
		IllegalArgumentException missingJwks = assertThrows(IllegalArgumentException.class,
				() -> config.jwtDecoder(" ", ISSUER, "unused", AUDIENCE, false));
		assertTrue(missingJwks.getMessage().contains("OAUTH_ISSUER_URI"));
		assertTrue(missingJwks.getMessage().contains("OAUTH_JWK_SET_URI"));
		assertThrows(IllegalArgumentException.class, () -> config.jwtDecoder("http://localhost/jwks", ISSUER, "unused", " ", false));
		JwtDecoder normalized = config.jwtDecoder("http://127.0.0.1:" + server.getAddress().getPort() + "/jwks",
				ISSUER + "/", "unused", AUDIENCE, false);
		assertDoesNotThrow(() -> normalized.decode(token(key, ISSUER, AUDIENCE, Instant.now().plusSeconds(300), List.of())));
	}

	@Test
	void rejectsUnsafeAlgorithmsAndMissingAudience() throws Exception {
		JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer(ISSUER).audience(AUDIENCE).subject("user")
				.expirationTime(Date.from(Instant.now().plusSeconds(300))).build();
		String unsigned = new PlainJWT(new PlainHeader(), claims).serialize();
		SignedJWT hmac = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).keyID(key.getKeyID()).build(), claims);
		hmac.sign(new MACSigner(key.toRSAPublicKey().getEncoded()));
		String noAudience = token(key, ISSUER, null, Instant.now().plusSeconds(300), List.of());
		for (String value : List.of(unsigned, hmac.serialize(), noAudience)) {
			assertThrows(JwtException.class, () -> decoder.decode(value));
		}
	}

	@Test
	void missingAclRulesGrantNothing() {
		DataFetcher fetcher = new DataFetcher();
		for (DataFetcher.AclType type : DataFetcher.AclType.values()) {
			String guest = fetcher.getAclWhereClause(type, List.of("GUEST"));
			assertEquals(guest, fetcher.getAclWhereClause(type, List.of("UNKNOWN_ROLE", "GUEST")));
			assertEquals("(false)", fetcher.getAclWhereClause(type, List.of("UNKNOWN_ROLE")));
			assertEquals("(false)", fetcher.getAclWhereClause(type, List.of()));
		}
	}
}
