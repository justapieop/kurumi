package dev.justapie.kurumi.infrastructure.auth.oauth2;

import dev.justapie.kurumi.application.auth.ports.in.OAuthAccountUseCase;
import dev.justapie.kurumi.application.auth.ports.out.OAuthAccountRepository;
import dev.justapie.kurumi.application.auth.ports.out.OAuthProviders;
import dev.justapie.kurumi.application.auth.ports.out.OAuthSession;
import dev.justapie.kurumi.application.auth.services.OAuthAccountService;
import dev.justapie.kurumi.application.user.ports.out.UserIdGenerator;
import dev.justapie.kurumi.infrastructure.security.UseCaseAuthorization;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.apache.hc.core5.util.Timeout;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.web.client.RestClient;

import java.net.InetAddress;
import java.net.UnknownHostException;

@Configuration(proxyBeanMethods = false)
class OAuth2Configuration {
    @Bean
    OAuthAccountUseCase oauthAccounts(UseCaseAuthorization authorization, OAuthAccountRepository accounts,
                                     OAuthProviders providers, OAuthSession session, UserIdGenerator ids) {
        return authorization.protect(OAuthAccountUseCase.class, new OAuthAccountService(accounts, providers, session, ids));
    }

    @Bean
    HttpSessionSecurityContextRepository sessionContexts() {
        var repository = new HttpSessionSecurityContextRepository();
        repository.setDisableUrlRewriting(true);
        return repository;
    }

    @Bean
    SecurityContextHolderFilter sessionAuthentication(HttpSessionSecurityContextRepository contexts) {
        return new SecurityContextHolderFilter(contexts);
    }

    @Bean
    HttpComponentsClientHttpRequestFactory oauthRequests() {
        var timeout = Timeout.ofSeconds(5);
        var connections = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(new PublicDns())
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(timeout)
                        .setSocketTimeout(timeout).build()).build();
        var http = HttpClients.custom().setConnectionManager(connections)
                .setDefaultRequestConfig(RequestConfig.custom().setConnectionRequestTimeout(timeout)
                        .setResponseTimeout(timeout).build())
                .disableAutomaticRetries().disableRedirectHandling().disableCookieManagement().build();
        return new HttpComponentsClientHttpRequestFactory(http);
    }

    @Bean
    OAuth2Http oauthHttp(HttpComponentsClientHttpRequestFactory oauthRequests) {
        return new OAuth2Http(RestClient.builder().requestFactory(oauthRequests));
    }

    // Check the addresses used for the connection, without a second DNS lookup.
    static final class PublicDns extends SystemDefaultDnsResolver {
        @Override
        public InetAddress[] resolve(String host) throws UnknownHostException {
            var addresses = super.resolve(host);
            for (var address : addresses) {
                var bytes = address.getAddress();
                if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                        || address.isSiteLocalAddress() || address.isMulticastAddress()
                        || (bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc)
                        || (bytes.length == 4 && (bytes[0] == 0 || (bytes[0] == 100 && (bytes[1] & 0xc0) == 64)))) {
                    throw new UnknownHostException("OAuth endpoint resolved to a non-public address");
                }
            }
            return addresses;
        }
    }
}
