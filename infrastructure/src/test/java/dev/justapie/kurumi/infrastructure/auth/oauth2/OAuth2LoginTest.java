package dev.justapie.kurumi.infrastructure.auth.oauth2;

import dev.justapie.kurumi.application.auth.OAuthFailure;
import dev.justapie.kurumi.application.auth.ports.in.OAuthAccountUseCase;
import dev.justapie.kurumi.domain.auth.ExternalIdentity;
import dev.justapie.kurumi.domain.user.UserId;
import dev.justapie.kurumi.infrastructure.adapter.user.out.cuid2.UserIdAdapter;
import dev.justapie.kurumi.infrastructure.auth.LoginMethodAccess;
import dev.justapie.kurumi.infrastructure.auth.providers.OAuth2Provider;
import dev.justapie.kurumi.infrastructure.security.UseCaseAuthorization;
import dev.justapie.kurumi.infrastructure.security.UseCaseAuthorization.KurumiPrincipal;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.aopalliance.intercept.MethodInterceptor;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.web.context.HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;

class OAuth2LoginTest {
    private static final String START = "/auth/oauth2/authorize/team";
    private static final String REGISTER = "/auth/oauth2/register/team";
    private static final String LINK = "/auth/oauth2/link/team";
    private static final String LINKS = "/auth/oauth2/links";
    private static final String UNLINK = "/auth/oauth2/unlink/team";
    private static final String CALLBACK = "/auth/oauth2/callback/team";
    private static final String BASE = "https://app.example";
    private static EmbeddedPostgres postgres;
    private static JdbcTemplate db;

    private final MockHttpSession browser = new MockHttpSession();
    private final OAuth2Credentials.Source credentials = mock(OAuth2Credentials.Source.class);
    private final Map<String, String> pending = new HashMap<>();
    private MockMvc mvc;
    private OAuthAccountUseCase accounts;
    private MockRestServiceServer server;

    @BeforeAll
    static void migrate() throws Exception {
        postgres = EmbeddedPostgres.start();
        var source = postgres.getPostgresDatabase();
        Flyway.configure().locations("filesystem:" + System.getProperty("kurumi.test.migrations"))
                .dataSource(source).load().migrate();
        try (var conn = source.getConnection(); var stmt = conn.createStatement()) {
            stmt.execute("CREATE ROLE oauth_test LOGIN IN ROLE kurumi_runtime");
        }
        db = new JdbcTemplate(source);
    }

    @AfterAll
    static void close() throws Exception {
        if (postgres != null) postgres.close();
    }

    @RestController
    static class SessionProbe {
        @GetMapping("/probe")
        String who() {
            var auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth == null) return "anonymous";
            assertInstanceOf(KurumiPrincipal.class, auth.getPrincipal());
            assertTrue(auth.getAuthorities().isEmpty());
            assertNull(auth.getCredentials());
            return auth.getName();
        }
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void prepare() {
        db.execute("TRUNCATE login_methods, users CASCADE");
        db.execute("INSERT INTO login_methods (id, type, enabled) VALUES ('team', 'OAUTH2', true)");
        db.execute("""
                INSERT INTO oauth_providers (provider_id, authorization_uri, token_uri, user_info_uri,
                    user_id_attribute, scopes) VALUES ('team', 'https://login.example/auth',
                    'https://login.example/token', 'https://api.example/account', 'uid', 'read profile')
                """);
        db.execute("INSERT INTO users (value, state, suspended) VALUES ('local', 1, false)");
        db.execute("INSERT INTO external_identities VALUES ('local', 'team', '784')");

        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        doAnswer(call -> pending.put(call.getArgument(0), call.getArgument(1)))
                .when(values).set(anyString(), anyString(), eq(Duration.ofMinutes(5)));
        when(values.getAndDelete(anyString())).thenAnswer(call -> pending.remove(call.getArgument(0)));

        var methods = mock(LoginMethodAccess.class);
        when(methods.isEnabled(anyString())).thenAnswer(call -> db.queryForObject(
                "SELECT EXISTS (SELECT FROM login_methods WHERE id = ? AND enabled)", Boolean.class,
                call.getArgument(0, String.class)));
        when(credentials.load("team")).thenReturn(new OAuth2Credentials("client", "secret"));
        when(credentials.load("backup")).thenReturn(new OAuth2Credentials("backup-client", "backup-secret"));
        var beans = new StaticListableBeanFactory();
        beans.addBean("oauth", credentials);
        var runtime = new JdbcTemplate(postgres.getDatabase("oauth_test", "postgres"));
        var registrations = new OAuth2Registrations(methods, new OAuth2Provider(BASE), runtime,
                beans.getBeanProvider(OAuth2Credentials.Source.class));
        var builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        var configuration = new OAuth2Configuration();
        var contexts = configuration.sessionContexts();
        var authorization = new UseCaseAuthorization(
                new DefaultPointcutAdvisor((MethodInterceptor) invocation -> invocation.proceed()));
        accounts = configuration.oauthAccounts(authorization, new JdbcOAuthAccountRepository(runtime),
                registrations, new SpringOAuthSession(), new UserIdAdapter());
        var controller = new OAuth2LoginController(registrations, accounts,
                new OAuth2State(redis), new OAuth2Http(builder), contexts);
        mvc = MockMvcBuilders.standaloneSetup(controller, new SessionProbe())
                .addFilters(configuration.sessionAuthentication(contexts)).build();
    }

    private static Map<String, String> params(String form) {
        var result = new HashMap<String, String>();
        for (var item : form.split("&")) {
            var parts = item.split("=", 2);
            assertNull(result.put(parts[0], URLDecoder.decode(parts[1], StandardCharsets.UTF_8)));
        }
        return result;
    }

    private Map<String, String> start() throws Exception {
        var response = mvc.perform(get(START).session(browser)).andExpect(status().isFound())
                .andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse();
        var location = URI.create(response.getRedirectedUrl());
        assertEquals("login.example", location.getHost());
        assertFalse(location.toString().contains("secret"));
        var params = params(location.getRawQuery());
        assertEquals("client", params.get("client_id"));
        assertEquals("code", params.get("response_type"));
        assertEquals(BASE + CALLBACK, params.get("redirect_uri"));
        assertEquals("S256", params.get("code_challenge_method"));
        assertFalse(params.containsKey("code_verifier"));
        assertFalse(pending.toString().contains("secret"));
        return params;
    }

    private void provider(String userInfo) {
        server.expect(requestTo("https://login.example/token")).andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("""
                        {"access_token":"temporary","token_type":"Bearer","expires_in":300}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://api.example/account")).andExpect(method(HttpMethod.GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer temporary"))
                .andRespond(withSuccess(userInfo, MediaType.APPLICATION_JSON));
    }

    private void callback(String state, int expected) throws Exception {
        mvc.perform(get(CALLBACK).session(browser).param("state", state).param("code", "auth-code"))
                .andExpect(status().is(expected)).andExpect(content().string(""));
    }

    private void authenticate(KurumiPrincipal principal) {
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
        browser.setAttribute(SPRING_SECURITY_CONTEXT_KEY, context);
    }

    private String startLink() throws Exception {
        return startPost(LINK);
    }

    private String startPost(String path) throws Exception {
        var response = mvc.perform(post(path).session(browser).header("Origin", BASE))
                .andExpect(status().isSeeOther()).andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse();
        var location = URI.create(response.getRedirectedUrl());
        assertEquals("login.example", location.getHost());
        var parameters = params(location.getRawQuery());
        assertEquals(BASE + CALLBACK, parameters.get("redirect_uri"));
        assertEquals("S256", parameters.get("code_challenge_method"));
        return parameters.get("state");
    }

    @Test
    void registrationCreatesAnUnverifiedLinkedUserAndRequiresApprovalBeforeLogin() throws Exception {
        var state = startPost(REGISTER);
        provider("""
                {"uid":"New-ID","email":"local@example.com","email_verified":true,"role":"admin"}
                """);
        mvc.perform(get(CALLBACK).session(browser).param("state", state).param("code", "auth-code")
                        .param("user_id", "local").param("provider_account_id", "forged").param("flow", "login"))
                .andExpect(status().isCreated()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().string("{\"state\":\"UNVERIFIED\"}"));
        server.verify();
        assertNull(browser.getAttribute(SPRING_SECURITY_CONTEXT_KEY));
        callback(state, 400);
        var id = db.queryForObject("""
                SELECT u.value FROM users u JOIN external_identities e ON u.value = e.user_id
                WHERE e.provider = 'team' AND e.provider_account_id = 'New-ID'
                    AND u.created_at IS NOT NULL AND u.state = 0 AND u.suspended = false
                """, String.class);
        assertNotEquals("local", id);
        assertNotEquals("New-ID", id);
        assertEquals(2, db.queryForObject("SELECT count(*) FROM users", Integer.class));
        assertEquals(2, db.queryForObject("SELECT count(*) FROM external_identities", Integer.class));

        server.reset();
        provider("{\"uid\":\"New-ID\"}");
        callback(start().get("state"), 403);
        server.verify();
        mvc.perform(get("/probe").session(browser)).andExpect(content().string("anonymous"));
        db.update("UPDATE users SET state = 1 WHERE value = ?", id);
        server.reset();
        provider("{\"uid\":\"New-ID\"}");
        callback(start().get("state"), 204);
        server.verify();
        mvc.perform(get("/probe").session(browser)).andExpect(content().string(id));
    }

    @Test
    void registrationRequiresASameOriginPostAndASignedOutSessionThroughout() throws Exception {
        mvc.perform(get(REGISTER).session(browser)).andExpect(status().isMethodNotAllowed());
        mvc.perform(post(REGISTER).session(browser)).andExpect(status().isForbidden());
        mvc.perform(post(REGISTER).session(browser).header("Origin", BASE + ".evil")).andExpect(status().isForbidden());
        mvc.perform(post("/auth/oauth2/register/password").header("Origin", BASE)).andExpect(status().isNotFound());
        assertTrue(pending.isEmpty());
        verifyNoInteractions(credentials);
        var state = startPost(REGISTER);
        authenticate(new KurumiPrincipal(new UserId("local")));
        mvc.perform(post(REGISTER).session(browser).header("Origin", BASE)).andExpect(status().isConflict());
        callback(state, 409);
        assertTrue(pending.isEmpty());
        mvc.perform(get("/probe").session(browser)).andExpect(content().string("local"));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM users", Integer.class));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void registrationNeverSignsInOrReplacesAnExistingIdentity(int userState) throws Exception {
        db.update("UPDATE users SET state = ?", userState);
        provider("{\"uid\":784}");
        callback(startPost(REGISTER), 409);
        server.verify();
        assertNull(browser.getAttribute(SPRING_SECURITY_CONTEXT_KEY));
        assertEquals(userState, db.queryForObject("SELECT state FROM users", Integer.class));
        assertEquals("local", db.queryForObject("SELECT user_id FROM external_identities", String.class));
    }

    @Test
    void loginCannotBecomeRegistrationThroughRequestParameters() throws Exception {
        provider("{\"uid\":\"unknown\"}");
        mvc.perform(get(CALLBACK).session(browser).param("state", start().get("state")).param("code", "auth-code")
                        .param("flow", "register").param("register", "true"))
                .andExpect(status().isForbidden());
        server.verify();
        assertEquals(1, db.queryForObject("SELECT count(*) FROM users", Integer.class));
    }

    @Test
    void registrationRequiresTheOriginalBrowserAndAValidProviderAccount() throws Exception {
        var state = startPost(REGISTER);
        mvc.perform(get(CALLBACK).session(new MockHttpSession()).param("state", state).param("code", "auth-code"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(CALLBACK).session(browser).param("state", state).param("error", "access_denied"))
                .andExpect(status().isBadRequest());
        callback(state, 400);
        provider("{\"email\":\"known@example.com\",\"email_verified\":true}");
        callback(startPost(REGISTER), 502);
        server.verify();
        assertTrue(pending.isEmpty());
        assertNull(browser.getAttribute(SPRING_SECURITY_CONTEXT_KEY));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM users", Integer.class));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM external_identities", Integer.class));
    }

    @Test
    void registrationDoesNotCreateAUserIfTheProviderIsDisabledDuringExchange() throws Exception {
        var state = startPost(REGISTER);
        server.expect(requestTo("https://login.example/token")).andRespond(withSuccess("""
                {"access_token":"temporary","token_type":"Bearer","expires_in":300}
                """, MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://api.example/account"))
                .andExpect(request -> db.execute("UPDATE login_methods SET enabled = false"))
                .andRespond(withSuccess("{\"uid\":\"unlinked\"}", MediaType.APPLICATION_JSON));
        callback(state, 404);
        server.verify();
        assertEquals(1, db.queryForObject("SELECT count(*) FROM users", Integer.class));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM external_identities", Integer.class));
    }

    @Test
    void concurrentRegistrationOfOneIdentityLeavesExactlyOneNewUser() throws Exception {
        var ready = new CyclicBarrier(2);
        Callable<Integer> register = () -> {
            ready.await(10, TimeUnit.SECONDS);
            try {
                accounts.register(new ExternalIdentity("team", "raced"));
                return 201;
            } catch (OAuthFailure failure) {
                assertEquals(OAuthFailure.Reason.IDENTITY_IN_USE, failure.reason());
                return 409;
            }
        };
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(register);
            var second = pool.submit(register);
            assertEquals(Set.of(201, 409), Set.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)));
        }
        assertEquals(2, db.queryForObject("SELECT count(*) FROM users", Integer.class));
        assertEquals(1, db.queryForObject("""
                SELECT count(*) FROM external_identities e JOIN users u ON e.user_id = u.value
                WHERE e.provider = 'team' AND e.provider_account_id = 'raced' AND u.state = 0
                """, Integer.class));
    }

    private void linkBackup() {
        db.execute("INSERT INTO login_methods (id, type, enabled) VALUES ('backup', 'OAUTH2', true)");
        db.execute("""
                INSERT INTO oauth_providers (provider_id, authorization_uri, token_uri, user_info_uri, user_id_attribute)
                SELECT 'backup', authorization_uri, token_uri, user_info_uri, user_id_attribute
                FROM oauth_providers WHERE provider_id = 'team'
                """);
        db.execute("INSERT INTO external_identities VALUES ('local', 'backup', '784')");
    }

    @Test
    void linksToTheSignedInUserAndAllowsSubsequentLoginWithoutReplacingTheSession() throws Exception {
        linkBackup();
        db.execute("DELETE FROM external_identities WHERE provider = 'team'");
        var redirect = mvc.perform(get("/auth/oauth2/authorize/backup").session(browser))
                .andExpect(status().isFound()).andReturn().getResponse().getRedirectedUrl();
        provider("{\"uid\":784}");
        mvc.perform(get("/auth/oauth2/callback/backup").session(browser)
                        .param("state", params(URI.create(redirect).getRawQuery()).get("state")).param("code", "auth-code"))
                .andExpect(status().isNoContent());
        server.verify();
        server.reset();
        var session = browser.getId();
        var context = browser.getAttribute(SPRING_SECURITY_CONTEXT_KEY);
        var state = startLink();
        provider("{\"uid\":\"New-ID\",\"email\":\"ignored@example.com\"}");
        callback(state, 204);
        callback(state, 400);
        server.verify();
        assertEquals(session, browser.getId());
        assertSame(context, browser.getAttribute(SPRING_SECURITY_CONTEXT_KEY));
        assertEquals("local", db.queryForObject("""
                SELECT user_id FROM external_identities WHERE provider = 'team' AND provider_account_id = 'New-ID'
                """, String.class));

        browser.removeAttribute(SPRING_SECURITY_CONTEXT_KEY);
        server.reset();
        provider("{\"uid\":\"New-ID\"}");
        callback(start().get("state"), 204);
        server.verify();
        mvc.perform(get("/probe").session(browser)).andExpect(content().string("local"));
    }

    @Test
    void linksTheFirstProviderToTheSessionUserIgnoringSuppliedIds() throws Exception {
        db.execute("INSERT INTO users (value, state, suspended) VALUES ('another', 1, false)");
        authenticate(new KurumiPrincipal(new UserId("another")));
        var state = startLink();
        provider("{\"uid\":\"verified\"}");
        mvc.perform(get(CALLBACK).session(browser).param("state", state).param("code", "auth-code")
                        .param("user_id", "local").param("provider_account_id", "forged"))
                .andExpect(status().isNoContent());
        server.verify();
        assertEquals("verified", db.queryForObject("""
                SELECT provider_account_id FROM external_identities WHERE user_id = 'another' AND provider = 'team'
                """, String.class));
    }

    @Test
    void requiresARealUserAndASameOriginPostToStartLinking() throws Exception {
        mvc.perform(post(LINK).session(browser).header("Origin", BASE)).andExpect(status().isUnauthorized());
        authenticate(new KurumiPrincipal(Optional.empty()));
        mvc.perform(post(LINK).session(browser).header("Origin", BASE)).andExpect(status().isUnauthorized());
        authenticate(new KurumiPrincipal(new UserId("local")));
        mvc.perform(get(LINK).session(browser)).andExpect(status().isMethodNotAllowed());
        mvc.perform(post(LINK).session(browser)).andExpect(status().isForbidden());
        mvc.perform(post(LINK).session(browser).header("Origin", BASE + ".evil")).andExpect(status().isForbidden());
        mvc.perform(post(LINK).session(browser).header("Origin", BASE, BASE)).andExpect(status().isForbidden());
        assertTrue(pending.isEmpty());
        verifyNoInteractions(credentials);
    }

    @Test
    void refusesToLinkAfterLogoutOrAChangeOfUserInTheSameSession() throws Exception {
        db.execute("INSERT INTO users (value, state, suspended) VALUES ('another', 1, false)");
        authenticate(new KurumiPrincipal(new UserId("local")));
        var first = startLink();
        var second = startLink();
        browser.removeAttribute(SPRING_SECURITY_CONTEXT_KEY);
        callback(first, 401);
        authenticate(new KurumiPrincipal(new UserId("another")));
        callback(second, 400);
        assertTrue(pending.isEmpty());
        assertEquals(1, db.queryForObject("SELECT count(*) FROM external_identities", Integer.class));
    }

    @Test
    void cannotTurnOrdinarySignInIntoLinkingThroughCallbackParameters() throws Exception {
        authenticate(new KurumiPrincipal(new UserId("local")));
        provider("{\"uid\":\"unlinked\"}");
        mvc.perform(get(CALLBACK).session(browser).param("state", start().get("state")).param("code", "auth-code")
                        .param("link", "true").param("user_id", "local"))
                .andExpect(status().isForbidden());
        server.verify();
        assertEquals(1, db.queryForObject("SELECT count(*) FROM external_identities", Integer.class));
    }

    @Test
    void linkingIsIdempotentButNeverTransfersAnIdentityToAnotherUser() throws Exception {
        authenticate(new KurumiPrincipal(new UserId("local")));
        provider("{\"uid\":784}");
        callback(startLink(), 204);
        server.verify();
        server.reset();
        db.execute("INSERT INTO users (value, state, suspended) VALUES ('another', 1, false)");
        authenticate(new KurumiPrincipal(new UserId("another")));
        provider("{\"uid\":784}");
        callback(startLink(), 409);
        server.verify();
        mvc.perform(get("/probe").session(browser)).andExpect(content().string("another"));
        assertEquals("local", db.queryForObject("SELECT user_id FROM external_identities", String.class));
    }

    @Test
    void refusesASecondAccountFromTheSameProviderWithoutReplacingTheFirst() throws Exception {
        authenticate(new KurumiPrincipal(new UserId("local")));
        provider("{\"uid\":\"second\"}");
        callback(startLink(), 409);
        server.verify();
        assertEquals("784", db.queryForObject("SELECT provider_account_id FROM external_identities", String.class));
    }

    @Test
    void listsAndUnlinksOnlyTheCurrentUsersProvidersAndBlocksSubsequentSignIn() throws Exception {
        linkBackup();
        db.execute("INSERT INTO users (value, state, suspended) VALUES ('another', 1, false)");
        db.execute("INSERT INTO external_identities VALUES ('another', 'team', 'other-id')");
        authenticate(new KurumiPrincipal(new UserId("local")));
        var context = browser.getAttribute(SPRING_SECURITY_CONTEXT_KEY);
        mvc.perform(get(LINKS).session(browser)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().string("[\"backup\",\"team\"]"));
        mvc.perform(post(UNLINK).session(browser).header("Origin", BASE)
                        .param("user_id", "another").param("provider_account_id", "other-id"))
                .andExpect(status().isNoContent()).andExpect(content().string(""));
        assertSame(context, browser.getAttribute(SPRING_SECURITY_CONTEXT_KEY));
        mvc.perform(get(LINKS).session(browser)).andExpect(content().string("[\"backup\"]"));
        mvc.perform(post(UNLINK).session(browser).header("Origin", BASE)).andExpect(status().isNotFound());
        assertEquals("another", db.queryForObject(
                "SELECT user_id FROM external_identities WHERE provider = 'team'", String.class));
        verify(credentials, never()).load("team");
        browser.removeAttribute(SPRING_SECURITY_CONTEXT_KEY);
        provider("{\"uid\":784}");
        callback(start().get("state"), 403);
        server.verify();
    }

    @Test
    void requiresActiveUserAndSameOriginPostForUnlinking() throws Exception {
        linkBackup();
        mvc.perform(get(LINKS).session(browser)).andExpect(status().isUnauthorized());
        mvc.perform(post(UNLINK).session(browser)).andExpect(status().isUnauthorized());
        mvc.perform(post(UNLINK).session(browser).header("Origin", BASE)).andExpect(status().isUnauthorized());
        authenticate(new KurumiPrincipal(Optional.empty()));
        mvc.perform(post(UNLINK).session(browser).header("Origin", BASE)).andExpect(status().isUnauthorized());
        authenticate(new KurumiPrincipal(new UserId("local")));
        mvc.perform(get(UNLINK).session(browser)).andExpect(status().isMethodNotAllowed());
        mvc.perform(post(UNLINK).session(browser)).andExpect(status().isForbidden());
        mvc.perform(post(UNLINK).session(browser).header("Origin", BASE + ".evil")).andExpect(status().isForbidden());
        db.execute("UPDATE users SET suspended = true");
        mvc.perform(post(UNLINK).session(browser).header("Origin", BASE)).andExpect(status().isForbidden());
        mvc.perform(get(LINKS).session(browser)).andExpect(status().isForbidden());
        assertEquals(2, db.queryForObject("SELECT count(*) FROM external_identities", Integer.class));
        verifyNoInteractions(credentials);
    }

    @Test
    void keepsTheLastSignInMethodDespiteEnabledPasswordOrDisabledBackup() throws Exception {
        authenticate(new KurumiPrincipal(new UserId("local")));
        db.execute("INSERT INTO login_methods (id, type, enabled) VALUES ('password', 'PASSWORD', true)");
        mvc.perform(post(UNLINK).session(browser).header("Origin", BASE)).andExpect(status().isConflict());
        linkBackup();
        db.execute("UPDATE login_methods SET enabled = false WHERE id = 'backup'");
        mvc.perform(post(UNLINK).session(browser).header("Origin", BASE)).andExpect(status().isConflict());
        assertEquals(2, db.queryForObject("SELECT count(*) FROM external_identities", Integer.class));
        verifyNoInteractions(credentials);
    }

    @Test
    void canUnlinkDisabledProviderAndLinkADifferentAccountLater() throws Exception {
        linkBackup();
        authenticate(new KurumiPrincipal(new UserId("local")));
        db.execute("UPDATE login_methods SET enabled = false WHERE id = 'team'");
        mvc.perform(post(UNLINK).session(browser).header("Origin", BASE)).andExpect(status().isNoContent());
        verify(credentials, never()).load("team");
        db.execute("UPDATE login_methods SET enabled = true WHERE id = 'team'");
        provider("{\"uid\":\"replacement\"}");
        callback(startLink(), 204);
        server.verify();
        assertEquals("replacement", db.queryForObject(
                "SELECT provider_account_id FROM external_identities WHERE provider = 'team'", String.class));
    }

    @Test
    void checksAlternativeCredentialsAndRechecksEnablementBeforeDeleting() throws Exception {
        linkBackup();
        authenticate(new KurumiPrincipal(new UserId("local")));
        when(credentials.load("backup")).thenThrow(new IllegalStateException("missing")).thenAnswer(call -> {
            db.execute("UPDATE login_methods SET enabled = false WHERE id = 'backup'");
            return new OAuth2Credentials("client", "secret");
        });
        mvc.perform(post(UNLINK).session(browser).header("Origin", BASE)).andExpect(status().isServiceUnavailable());
        mvc.perform(post(UNLINK).session(browser).header("Origin", BASE)).andExpect(status().isConflict());
        assertEquals(2, db.queryForObject("SELECT count(*) FROM external_identities", Integer.class));
    }

    @Test
    void concurrentUnlinksLeaveOneSignInMethod() throws Exception {
        linkBackup();
        authenticate(new KurumiPrincipal(new UserId("local")));
        var other = new MockHttpSession();
        other.setAttribute(SPRING_SECURITY_CONTEXT_KEY, browser.getAttribute(SPRING_SECURITY_CONTEXT_KEY));
        var ready = new CyclicBarrier(2);
        when(credentials.load(anyString())).thenAnswer(call -> {
            ready.await(10, TimeUnit.SECONDS);
            return new OAuth2Credentials("client", "secret");
        });
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> mvc.perform(post(UNLINK).session(browser).header("Origin", BASE))
                    .andReturn().getResponse().getStatus());
            var second = pool.submit(() -> mvc.perform(post("/auth/oauth2/unlink/backup")
                    .session(other).header("Origin", BASE)).andReturn().getResponse().getStatus());
            assertEquals(Set.of(204, 409), Set.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)));
        }
        assertEquals(1, db.queryForObject("SELECT count(*) FROM external_identities", Integer.class));
    }

    @Test
    void refusesInactiveUsersAtStartAndOnCallback() throws Exception {
        authenticate(new KurumiPrincipal(new UserId("local")));
        var state = startLink();
        db.execute("UPDATE users SET suspended = true");
        callback(state, 403);
        mvc.perform(post(LINK).session(browser).header("Origin", BASE)).andExpect(status().isForbidden());
        assertTrue(pending.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"UPDATE users SET suspended = true", "UPDATE login_methods SET enabled = false"})
    void rechecksEligibilityAfterTheProviderExchange(String change) throws Exception {
        authenticate(new KurumiPrincipal(new UserId("local")));
        var state = startLink();
        server.expect(requestTo("https://login.example/token")).andRespond(withSuccess("""
                {"access_token":"temporary","token_type":"Bearer","expires_in":300}
                """, MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://api.example/account"))
                .andExpect(request -> db.execute(change))
                .andRespond(withSuccess("{\"uid\":\"new-account\"}", MediaType.APPLICATION_JSON));
        callback(state, 403);
        server.verify();
        assertEquals(1, db.queryForObject("SELECT count(*) FROM external_identities", Integer.class));
    }

    @Test
    void authenticatesOnlyTheLinkedLocalUserWithPkceAndFreshCredentials() throws Exception {
        var before = browser.getId();
        var parameters = start();
        assertEquals(Set.of("read", "profile"), Set.of(parameters.get("scope").split(" ")));
        when(credentials.load("team")).thenReturn(new OAuth2Credentials("client", "rotated"));
        server.expect(requestTo("https://login.example/token")).andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Basic " + Base64.getEncoder()
                        .encodeToString("client:rotated".getBytes(StandardCharsets.UTF_8))))
                .andExpect(request -> {
                    var form = params(((MockClientHttpRequest) request).getBodyAsString());
                    assertEquals("auth-code", form.get("code"));
                    assertEquals("authorization_code", form.get("grant_type"));
                    assertEquals(BASE + CALLBACK, form.get("redirect_uri"));
                    assertFalse(form.containsKey("client_secret"));
                    var verifier = form.get("code_verifier");
                    assertNotNull(verifier);
                    assertEquals(parameters.get("code_challenge"), challenge(verifier));
                }).andRespond(withSuccess("""
                        {"access_token":"temporary","token_type":"Bearer","expires_in":300}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://api.example/account"))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer temporary"))
                .andRespond(withSuccess("{\"uid\":784,\"id\":\"ignored\"}", MediaType.APPLICATION_JSON));
        callback(parameters.get("state"), 204);
        assertNotEquals(before, browser.getId());
        assertTrue(pending.isEmpty());
        server.verify();
        mvc.perform(get("/probe").session(browser)).andExpect(content().string("local"));
        assertNull(SecurityContextHolder.getContext().getAuthentication());
        callback(parameters.get("state"), 400);
    }

    private static String challenge(String verifier) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void supportsPostAuthenticationWithoutScopes() throws Exception {
        db.execute("UPDATE oauth_providers SET scopes = '', client_authentication_method = 'client_secret_post'");
        var attempt = start();
        assertFalse(attempt.containsKey("scope"));
        server.expect(requestTo("https://login.example/token")).andExpect(request -> {
            assertNull(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
            var form = params(((MockClientHttpRequest) request).getBodyAsString());
            assertEquals("client", form.get("client_id"));
            assertEquals("secret", form.get("client_secret"));
        }).andRespond(withSuccess("{\"access_token\":\"temp\",\"token_type\":\"Bearer\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://api.example/account"))
                .andRespond(withSuccess("{\"uid\":\"784\"}", MediaType.APPLICATION_JSON));
        callback(attempt.get("state"), 204);
        server.verify();
    }

    @Test
    void bindsStateToTheBrowserAndProviderAndConsumesItOnDenial() throws Exception {
        var state = start().get("state");
        mvc.perform(get(CALLBACK).session(new MockHttpSession()).param("state", state).param("code", "a"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/auth/oauth2/callback/different").session(browser).param("state", state).param("code", "a"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(CALLBACK).session(browser).param("state", state).param("error", "access_denied"))
                .andExpect(status().isBadRequest());
        callback(state, 400);
        verify(credentials, times(1)).load("team");
        assertTrue(pending.isEmpty());
    }

    @Test
    void rejectsConfigurationChangesAndDisabledProvidersBeforeCallingTokenEndpoint() throws Exception {
        var state = start().get("state");
        db.execute("UPDATE oauth_providers SET token_uri = 'https://different.example/token'");
        callback(state, 400);
        state = start().get("state");
        db.execute("UPDATE login_methods SET enabled = false");
        callback(state, 404);
        mvc.perform(get("/auth/oauth2/authorize/unknown")).andExpect(status().isNotFound());
        verify(credentials, times(3)).load("team");
    }

    @Test
    void expiredStateAndDuplicateParametersCannotReachTokenExchange() throws Exception {
        var state = start().get("state");
        pending.clear();
        callback(state, 400);
        var next = start().get("state");
        mvc.perform(get(CALLBACK).session(browser).param("state", next).param("code", "one", "two"))
                .andExpect(status().isBadRequest());
        callback(next, 400);
        verify(credentials, times(2)).load("team");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"uid\":null}", "{\"uid\":true}", "{\"uid\":\" \"}", "{\"uid\":{}}"})
    void neverFallsBackToAnotherIdentifier(String profile) throws Exception {
        provider(profile);
        callback(start().get("state"), 502);
        server.verify();
        mvc.perform(get("/probe").session(browser)).andExpect(content().string("anonymous"));
    }

    @Test
    void rejectsUnlinkedAccountWithoutCreatingOrLinkingAUser() throws Exception {
        provider("{\"uid\":\"other\",\"email\":\"local@example.com\"}");
        callback(start().get("state"), 403);
        server.verify();
        mvc.perform(get("/probe").session(browser)).andExpect(content().string("anonymous"));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM users", Integer.class));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM external_identities", Integer.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"suspended = true", "state = 2", "state = 0"})
    void rejectsInactiveUser(String restriction) throws Exception {
        db.execute("UPDATE users SET " + restriction);
        provider("{\"uid\":\"784\"}");
        callback(start().get("state"), 403);
        server.verify();
    }

    @Test
    void missingCredentialsAndUntrustedEndpointsFailClosed() throws Exception {
        db.execute("UPDATE oauth_providers SET scopes = 'openid profile'");
        mvc.perform(get(START)).andExpect(status().isServiceUnavailable());
        db.execute("UPDATE oauth_providers SET scopes = 'profile'");
        db.execute("UPDATE oauth_providers SET token_uri = 'https://127.0.0.1/token'");
        mvc.perform(get(START)).andExpect(status().isServiceUnavailable());
        verifyNoInteractions(credentials);
        db.execute("UPDATE oauth_providers SET token_uri = 'https://login.example/token'");
        when(credentials.load("team")).thenThrow(new IllegalStateException("secret"));
        mvc.perform(get(START)).andExpect(status().isServiceUnavailable()).andExpect(content().string(""));
    }

    @Test
    void rejectsLocalDestinationsAtConnectTime() {
        var resolver = new OAuth2Configuration.PublicDns();
        assertThrows(java.net.UnknownHostException.class, () -> resolver.resolve("127.0.0.1"));
        assertThrows(java.net.UnknownHostException.class, () -> resolver.resolve("169.254.169.254"));
        assertThrows(java.net.UnknownHostException.class, () -> resolver.resolve("10.0.0.1"));
        assertThrows(java.net.UnknownHostException.class, () -> resolver.resolve("::1"));
    }

    @Test
    void neverFollowsProviderRedirectsOrReturnsProviderErrors() throws Exception {
        server.expect(requestTo("https://login.example/token")).andRespond(withStatus(
                org.springframework.http.HttpStatus.FOUND).location(URI.create("https://other.example")));
        callback(start().get("state"), 502);
        server.verify();
    }
}
