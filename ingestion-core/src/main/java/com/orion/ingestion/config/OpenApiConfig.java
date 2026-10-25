package com.orion.ingestion.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Contact;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.annotation.Value;

@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI orionOpenAPI(@Value("${orion.version:5.2.0}") String version) {
        return new OpenAPI()
                .info(new Info()
                        .title("ORION Ingestion Core & SRE Engine API")
                        .version(version)
                        .description("Autonomous production reliability, real-time telemetry ingestion, anomaly detection, and incident response platform.")
                        .contact(new Contact().name("ORION Reliability Engineering").email("sre@orion.internal"))
                        .license(new License().name("Apache 2.0").url("https://www.apache.org/licenses/LICENSE-2.0")))
                .addSecurityItem(new SecurityRequirement().addList("cookieAuth"))
                .components(new Components()
                        .addSecuritySchemes("cookieAuth",
                                new SecurityScheme()
                                        .type(SecurityScheme.Type.APIKEY)
                                        .in(SecurityScheme.In.COOKIE)
                                        .name("orion_access_token")
                                        .description("HttpOnly JWT session cookie")));
    }
}
