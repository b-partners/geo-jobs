package app.bpartners.geojobs.unit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import app.bpartners.geojobs.model.exception.DashboardUnavailableException;
import app.bpartners.geojobs.model.exception.PaymentRequiredException;
import app.bpartners.geojobs.repository.CommunityAuthorizationRepository;
import app.bpartners.geojobs.repository.model.community.CommunityAuthorization;
import app.bpartners.geojobs.repository.model.community.QuotaProvider;
import app.bpartners.geojobs.service.dashboard.AnalysisProjectApi;
import app.bpartners.geojobs.service.dashboard.AnalysisProjectBilling;
import app.bpartners.geojobs.service.dashboard.QuotaShadow;
import app.bpartners.geojobs.service.dashboard.component.AnalysisProject;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

class AnalysisProjectBillingTest {
  AnalysisProjectApi dashboardApi = mock(AnalysisProjectApi.class);
  AnalysisProjectApi analysisApi = mock(AnalysisProjectApi.class);
  CommunityAuthorizationRepository repository = mock(CommunityAuthorizationRepository.class);
  QuotaShadow quotaShadow = mock(QuotaShadow.class);
  AnalysisProjectBilling subject =
      new AnalysisProjectBilling(dashboardApi, analysisApi, quotaShadow, repository);
  final CommunityAuthorization billed =
      CommunityAuthorization.builder().dashboardApiKey("dashboardApiKey").build();
  final CommunityAuthorization billedByAnalysis =
      CommunityAuthorization.builder()
          .dashboardApiKey("dashboardApiKey")
          .analysisApiKey("analysisApiKey")
          .quotaProvider(QuotaProvider.ANALYSIS)
          .build();

  @Test
  void register_gives_the_dashboard_api_key_to_the_registration() {
    var apiKeys = new ArrayList<String>();
    var apis = new ArrayList<AnalysisProjectApi>();

    var actual =
        subject.register(
            billed,
            "subject",
            (api, apiKey) -> {
              apis.add(api);
              apiKeys.add(apiKey);
              return null;
            });

    assertTrue(actual);
    assertEquals(java.util.List.of("dashboardApiKey"), apiKeys);
    assertEquals(java.util.List.of(dashboardApi), apis);
  }

  @Test
  void register_gives_the_analysis_api_key_and_client_to_a_community_on_analysis() {
    var apiKeys = new ArrayList<String>();
    var apis = new ArrayList<AnalysisProjectApi>();

    var actual =
        subject.register(
            billedByAnalysis,
            "subject",
            (api, apiKey) -> {
              apis.add(api);
              apiKeys.add(apiKey);
              return null;
            });

    assertTrue(actual);
    assertEquals(java.util.List.of("analysisApiKey"), apiKeys);
    assertEquals(java.util.List.of(analysisApi), apis);
  }

  @Test
  void a_community_on_analysis_without_analysis_key_is_not_billed() {
    var community =
        CommunityAuthorization.builder()
            .dashboardApiKey("dashboardApiKey")
            .quotaProvider(QuotaProvider.ANALYSIS)
            .build();

    assertFalse(AnalysisProjectBilling.isBilled(community));
    assertFalse(
        subject.register(
            community,
            "subject",
            (api, apiKey) -> {
              throw new IllegalStateException("must not be called");
            }));
  }

  @Test
  void a_community_without_provider_is_on_the_dashboard() {
    assertEquals(QuotaProvider.DASHBOARD, billed.getQuotaProvider());
    assertTrue(AnalysisProjectBilling.isBilled(billed));
  }

  @Test
  void register_is_skipped_for_a_community_not_billed() {
    var actual =
        subject.register(
            CommunityAuthorization.builder().build(),
            "subject",
            (api, apiKey) -> {
              throw new IllegalStateException("must not be called");
            });

    assertFalse(actual);
  }

  @Test
  void register_swallows_insufficient_credits() {
    var actual =
        subject.register(
            billed,
            "subject",
            (api, apiKey) -> {
              throw clientError(HttpStatus.PAYMENT_REQUIRED);
            });

    assertFalse(actual);
  }

  @Test
  void register_rethrows_other_client_errors() {
    assertThrows(
        HttpClientErrorException.class,
        () ->
            subject.register(
                billed,
                "subject",
                (api, apiKey) -> {
                  throw clientError(HttpStatus.FORBIDDEN);
                }));
  }

  @Test
  void register_signals_an_unreachable_dashboard() {
    assertThrows(
        DashboardUnavailableException.class,
        () ->
            subject.register(
                billed,
                "subject",
                (api, apiKey) -> {
                  throw new ResourceAccessException("connection refused");
                }));
  }

  @Test
  void register_signals_a_dashboard_server_error() {
    assertThrows(
        DashboardUnavailableException.class,
        () ->
            subject.register(
                billed,
                "subject",
                (api, apiKey) -> {
                  throw HttpServerErrorException.create(
                      HttpStatus.SERVICE_UNAVAILABLE,
                      "error",
                      HttpHeaders.EMPTY,
                      new byte[0],
                      null);
                }));
  }

  @Test
  void register_signals_an_unreadable_dashboard_response() {
    assertThrows(
        DashboardUnavailableException.class,
        () ->
            subject.register(
                billed,
                "subject",
                (api, apiKey) -> {
                  throw new RestClientException(
                      "no suitable HttpMessageConverter found for content type [text/html]");
                }));
  }

  private static HttpClientErrorException clientError(HttpStatus status) {
    return HttpClientErrorException.create(status, "error", HttpHeaders.EMPTY, new byte[0], null);
  }

  @Test
  void checkCredits_reads_the_project_on_the_provider_of_the_community() {
    when(repository.findById("owner")).thenReturn(Optional.of(billedByAnalysis));
    when(analysisApi.get("analysisApiKey", "key"))
        .thenReturn(new AnalysisProject("key", false, false, false, List.of(), 1L, false));

    var thrown =
        assertThrows(
            PaymentRequiredException.class,
            () -> subject.checkCredits("owner", "key", "subject", "run this"));

    assertTrue(thrown.getMessage().contains("1 credit(s)"));
    verify(dashboardApi, never()).get(any(), any());
  }

  @Test
  void checkCredits_lets_a_sufficient_community_on_analysis_through() {
    when(repository.findById("owner")).thenReturn(Optional.of(billedByAnalysis));
    when(analysisApi.get("analysisApiKey", "key"))
        .thenReturn(new AnalysisProject("key", false, false, false, List.of(), 0L, true));

    assertDoesNotThrow(() -> subject.checkCredits("owner", "key", "subject", "run this"));
  }

  private static CommunityAuthorization shadowed() {
    return CommunityAuthorization.builder()
        .dashboardApiKey("dashboardApiKey")
        .analysisApiKey("analysisApiKey")
        .quotaProvider(QuotaProvider.SHADOW)
        .build();
  }

  @Test
  void a_shadowed_community_is_billed_on_the_dashboard_then_compared() {
    var community = shadowed();
    var apiKeys = new ArrayList<String>();
    var apis = new ArrayList<AnalysisProjectApi>();
    var registered = new AnalysisProject("key", true, false, true, List.of(), 1L, true);
    java.util.function.BiFunction<AnalysisProjectApi, String, AnalysisProject> registration =
        (api, apiKey) -> {
          apis.add(api);
          apiKeys.add(apiKey);
          return registered;
        };

    var actual = subject.register(community, "subject", registration);

    assertTrue(actual);
    assertEquals(List.of("dashboardApiKey"), apiKeys);
    assertEquals(List.of(dashboardApi), apis);
    verify(quotaShadow).compareRegistration(community, "subject", registered, registration);
  }

  @Test
  void a_shadowed_community_is_not_compared_when_its_dashboard_registration_fails() {
    assertThrows(
        DashboardUnavailableException.class,
        () ->
            subject.register(
                shadowed(),
                "subject",
                (api, apiKey) -> {
                  throw new ResourceAccessException("connection refused");
                }));

    verify(quotaShadow, never()).compareRegistration(any(), any(), any(), any());
  }

  @Test
  void a_shadowed_community_without_dashboard_key_is_not_billed() {
    var community =
        CommunityAuthorization.builder()
            .analysisApiKey("analysisApiKey")
            .quotaProvider(QuotaProvider.SHADOW)
            .build();

    assertFalse(AnalysisProjectBilling.isBilled(community));
  }

  @Test
  void checkCredits_of_a_shadowed_community_decides_on_the_dashboard_and_compares() {
    var community = shadowed();
    var project = new AnalysisProject("key", false, false, false, List.of(), 1L, true);
    when(repository.findById("owner")).thenReturn(Optional.of(community));
    when(dashboardApi.get("dashboardApiKey", "key")).thenReturn(project);

    assertDoesNotThrow(() -> subject.checkCredits("owner", "key", "subject", "run this"));

    verify(quotaShadow).compareCredits(community, "key", "subject", project);
    verify(analysisApi, never()).get(any(), any());
  }
}
