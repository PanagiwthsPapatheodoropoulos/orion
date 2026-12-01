package com.orion.ingestion.auth.oauth2;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.oidc.OidcScopes;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.authorization.client.InMemoryRegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.config.annotation.web.configuration.OAuth2AuthorizationServerConfiguration;
import org.springframework.security.oauth2.server.authorization.config.annotation.web.configurers.OAuth2AuthorizationServerConfigurer;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.security.oauth2.server.authorization.settings.ClientSettings;
import org.springframework.security.oauth2.server.authorization.settings.OAuth2TokenFormat;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.util.matcher.MediaTypeRequestMatcher;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

/** Off by default: the UI uses cookie sessions, and the RSA key below is generated per replica (needs a shared key before enabling with replicas > 1). */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "orion.oauth2.enabled", havingValue = "true")
public class AuthorizationServerConfig {

    @Value("${orion.oauth2.issuer-url:http://localhost:8080}")
    private String issuerUrl;

    /**
     * Protocol Endpoints Filter Chain (Order 1):
     * Handles /oauth2/authorize, /oauth2/token, /oauth2/jwks, /oauth2/revoke, /.well-known/*
     */
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public SecurityFilterChain authorizationServerSecurityFilterChain(HttpSecurity http) throws Exception {
        OAuth2AuthorizationServerConfigurer authServer = OAuth2AuthorizationServerConfigurer.authorizationServer();
        http
                .securityMatcher(authServer.getEndpointsMatcher())
                .with(authServer, as -> as.oidc(Customizer.withDefaults())) // Enable OpenID Connect 1.0
                .authorizeHttpRequests(a -> a.anyRequest().authenticated())
                // Redirect unauthenticated requests to login endpoint
                .exceptionHandling(exceptions -> exceptions
                        .defaultAuthenticationEntryPointFor(
                                new LoginUrlAuthenticationEntryPoint("/login"),
                                new MediaTypeRequestMatcher(MediaType.TEXT_HTML)
                        )
                )
                // Accept RFC 9068 Bearer JWT tokens for userinfo & client registrations
                .oauth2ResourceServer(oauth2 -> oauth2.jwt(Customizer.withDefaults()));

        return http.build();
    }

    /**
     * Registered Clients Repository:
     * - orion-ui: Public client (React SPA) requiring S256 PKCE with authorization_code & refresh_token grants.
     * - orion-worker: Confidential client with client_credentials grant for automated background ingestion/remediation.
     */
    @Value("${orion.oauth2.worker-client-secret:}")
    private String workerClientSecret;

    @Bean
    public RegisteredClientRepository registeredClientRepository(PasswordEncoder passwordEncoder) {
        RegisteredClient spaClient = RegisteredClient.withId(UUID.randomUUID().toString())
                .clientId("orion-ui")
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE) // Public client (no client secret)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN)
                .redirectUri("http://localhost:3000/callback")
                .redirectUri("https://localhost/callback")
                .postLogoutRedirectUri("http://localhost:3000")
                .scope(OidcScopes.OPENID)
                .scope(OidcScopes.PROFILE)
                .scope("orion:read")
                .scope("orion:write")
                .clientSettings(ClientSettings.builder()
                        .requireAuthorizationConsent(false)
                        .requireProofKey(true) // Enforce PKCE (RFC 7636)
                        .build())
                .tokenSettings(TokenSettings.builder()
                        .accessTokenFormat(OAuth2TokenFormat.SELF_CONTAINED) // RFC 9068 JWT
                        .accessTokenTimeToLive(Duration.ofMinutes(15))
                        .refreshTokenTimeToLive(Duration.ofDays(7))
                        .reuseRefreshTokens(false) // Refresh token rotation
                        .build())
                .build();

        RegisteredClient workerClient = RegisteredClient.withId(UUID.randomUUID().toString())
                .clientId("orion-worker")
                .clientSecret(passwordEncoder.encode(workerClientSecret))
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS)
                .scope("orion:internal")
                .tokenSettings(TokenSettings.builder()
                        .accessTokenTimeToLive(Duration.ofHours(1))
                        .build())
                .build();

        return new InMemoryRegisteredClientRepository(spaClient, workerClient);
    }

    /**
     * JWKS Source:
     * Exposes 2048-bit RSA Key Pair via Nimbus JOSE at /.well-known/jwks.json for token verification.
     */
    /** PKCS#8 DER, base64. Create: openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -outform DER | base64 -w0 */
    @Value("${orion.oauth2.rsa-private-key-base64:}")
    private String rsaPrivateKeyBase64;

    /** Only for tests / a single throw-away replica: every replica would otherwise sign with a different key. */
    @Value("${orion.oauth2.allow-ephemeral-key:false}")
    private boolean allowEphemeralKey;

    @Bean
    public JWKSource<SecurityContext> jwkSource() {
        try {
            RSAKey rsaKey;
            if (!rsaPrivateKeyBase64.isBlank()) {
                java.security.KeyFactory kf = java.security.KeyFactory.getInstance("RSA");
                java.security.interfaces.RSAPrivateCrtKey priv = (java.security.interfaces.RSAPrivateCrtKey) kf.generatePrivate(
                        new java.security.spec.PKCS8EncodedKeySpec(java.util.Base64.getMimeDecoder().decode(rsaPrivateKeyBase64.trim())));
                RSAPublicKey pub = (RSAPublicKey) kf.generatePublic(
                        new java.security.spec.RSAPublicKeySpec(priv.getModulus(), priv.getPublicExponent()));
                rsaKey = new RSAKey.Builder(pub).privateKey(priv).keyIDFromThumbprint().build();   // same kid on every replica
            } else if (allowEphemeralKey) {
                KeyPair kp = generateRsaKey();
                rsaKey = new RSAKey.Builder((RSAPublicKey) kp.getPublic()).privateKey((RSAPrivateKey) kp.getPrivate())
                        .keyIDFromThumbprint().build();
            } else {
                throw new IllegalStateException("orion.oauth2.rsa-private-key-base64 (ORION_OAUTH2_RSA_PRIVATE_KEY_BASE64) is required when OAuth2 is enabled");
            }
            return new ImmutableJWKSet<>(new JWKSet(rsaKey));
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Invalid OAuth2 signing key", e);
        }
    }

    private static KeyPair generateRsaKey() {
        try {
            KeyPairGenerator keyPairGenerator = KeyPairGenerator.getInstance("RSA");
            keyPairGenerator.initialize(2048);
            return keyPairGenerator.generateKeyPair();
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to generate RSA key pair for JWKS", ex);
        }
    }

    @Bean
    public JwtDecoder jwtDecoder(JWKSource<SecurityContext> jwkSource) {
        return OAuth2AuthorizationServerConfiguration.jwtDecoder(jwkSource);
    }

    @Bean
    public AuthorizationServerSettings authorizationServerSettings() {
        return AuthorizationServerSettings.builder()
                .issuer(issuerUrl)
                .build();
    }
}
