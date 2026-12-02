// SPDX-FileCopyrightText: NOI Techpark <digital@noi.bz.it>
//
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.opendatahub.api.timeseries.ninja.config;

import java.text.ParseException;

import com.nimbusds.jwt.JWTParser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtDecoders;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.SupplierJwtDecoder;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

	@Bean
	public JwtDecoder jwtDecoder(@Value("${ninja.security.jwt.jwk-set-uri:}") String jwkSetUri,
			@Value("${ninja.security.jwt.issuer:}") String issuer,
			@Value("${ninja.security.jwt.keycloak-issuer}") String keycloakIssuer,
			@Value("${keycloak.resource}") String audience,
			@Value("${ninja.security.jwt.accept-keycloak-tokens:false}") boolean acceptKeycloakTokens) {
		jwkSetUri = jwkSetUri.strip();
		issuer = issuer.strip();
		JwtDecoder keycloak = new SupplierJwtDecoder(() -> JwtDecoders.fromIssuerLocation(keycloakIssuer));
		if (jwkSetUri.isBlank() && issuer.isBlank()) {
			return keycloak;
		}
		if (jwkSetUri.isBlank() || issuer.isBlank()) {
			throw new IllegalArgumentException("OAUTH_ISSUER_URI and OAUTH_JWK_SET_URI must both be set");
		}
		if (audience.isBlank()) {
			throw new IllegalArgumentException("keycloak.resource must not be blank in IAM mode");
		}
		issuer = issuer.replaceFirst("/+$", "");
		NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(jwkSetUri).build();
		OAuth2TokenValidator<Jwt> audienceValidator = jwt -> jwt.getAudience() != null && jwt.getAudience().contains(audience)
				? OAuth2TokenValidatorResult.success()
				: OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "Invalid audience", null));
		decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(JwtValidators.createDefaultWithIssuer(issuer), audienceValidator));
		if (!acceptKeycloakTokens) {
			return decoder;
		}
		// Grace period of the IAM migration: callers inside the cluster bypass the
		// ingress hook and still present Keycloak tokens. Goes away, together with
		// OAUTH_ACCEPT_KEYCLOAK_TOKENS, once they fetch their JWT from IAM's /v1/token.
		String keycloakIss = keycloakIssuer.strip().replaceFirst("/+$", "");
		return token -> issuerOf(token).equals(keycloakIss) ? keycloak.decode(token) : decoder.decode(token);
	}

	private static String issuerOf(String token) {
		try {
			String issuer = JWTParser.parse(token).getJWTClaimsSet().getIssuer();
			return issuer == null ? "" : issuer.replaceFirst("/+$", "");
		} catch (ParseException e) {
			throw new BadJwtException("Malformed token", e);
		}
	}

	/**
	 * This is a public, bearer-only API: every request is let through regardless of
	 * authentication state, but a valid Bearer JWT (if present) is still parsed into
	 * the security context so downstream code (quota resolution, request logging) can
	 * read the caller's roles/subject via {@link com.opendatahub.api.timeseries.ninja.utils.SecurityUtils}.
	 */
	@Bean
	public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
		http
			.csrf(csrf -> csrf.disable())
			.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
			.authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
			.oauth2ResourceServer(oauth2 -> oauth2.jwt(Customizer.withDefaults()));
		return http.build();
	}

}
