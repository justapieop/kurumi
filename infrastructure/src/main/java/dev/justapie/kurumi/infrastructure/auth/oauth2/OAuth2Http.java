package dev.justapie.kurumi.infrastructure.auth.oauth2;

import dev.justapie.kurumi.domain.auth.ExternalIdentity;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.client.endpoint.RestClientAuthorizationCodeTokenResponseClient;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationExchange;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationResponse;
import org.springframework.security.oauth2.core.http.converter.OAuth2AccessTokenResponseHttpMessageConverter;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

import java.net.URI;

import static org.springframework.http.HttpStatus.BAD_GATEWAY;

final class OAuth2Http {
    private final RestClientAuthorizationCodeTokenResponseClient tokens = new RestClientAuthorizationCodeTokenResponseClient();
    private final RestClient resources;

    OAuth2Http(RestClient.Builder builder) {
        builder.defaultStatusHandler(status -> !status.is2xxSuccessful(), (request, response) -> {
            throw new OAuth2LoginFailure(BAD_GATEWAY);
        });
        this.resources = builder.build();
        this.tokens.setRestClient(builder.configureMessageConverters(converters ->
                converters.addCustomConverter(new OAuth2AccessTokenResponseHttpMessageConverter())).build());
    }

    ExternalIdentity exchange(ClientRegistration client, OAuth2AuthorizationRequest request, String code) {
        try {
            var response = OAuth2AuthorizationResponse.success(code).state(request.getState())
                    .redirectUri(client.getRedirectUri()).build();
            var grant = new OAuth2AuthorizationCodeGrantRequest(client, new OAuth2AuthorizationExchange(request, response));
            var token = this.tokens.getTokenResponse(grant).getAccessToken();
            if (!OAuth2AccessToken.TokenType.BEARER.equals(token.getTokenType())) {
                throw new OAuth2LoginFailure(BAD_GATEWAY);
            }

            var userInfo = client.getProviderDetails().getUserInfoEndpoint();
            var body = this.resources.get().uri(URI.create(userInfo.getUri()))
                    .headers(headers -> headers.setBearerAuth(token.getTokenValue()))
                    .accept(MediaType.APPLICATION_JSON).retrieve().body(JsonNode.class);
            var id = body == null ? null : body.get(userInfo.getUserNameAttributeName());
            if (id == null || !(id.isString() || id.isIntegralNumber())) {
                throw new OAuth2LoginFailure(BAD_GATEWAY);
            }
            return new ExternalIdentity(client.getRegistrationId(), id.asString());
        } catch (RuntimeException failure) {
            // Provider error messages and HTTP exceptions can include tokens or user data.
            throw new OAuth2LoginFailure(BAD_GATEWAY);
        }
    }
}
