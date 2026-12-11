package app.bpartners.geojobs.unit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import app.bpartners.geojobs.repository.model.community.CommunityAuthorization;
import app.bpartners.geojobs.repository.model.community.QuotaProvider;
import app.bpartners.geojobs.service.dashboard.AnalysisProjectApi;
import app.bpartners.geojobs.service.dashboard.QuotaShadow;
import app.bpartners.geojobs.service.dashboard.component.AnalysisProject;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;

class QuotaShadowTest {
  AnalysisProjectApi analysisApi = mock(AnalysisProjectApi.class);
  QuotaShadow subject = new QuotaShadow(analysisApi);
  final AnalysisProject dashboardProject =
      new AnalysisProject("key", true, false, true, List.of("MODEL_3D"), 1L, true);
  final CommunityAuthorization shadowed =
      CommunityAuthorization.builder()
          .dashboardApiKey("dashboardApiKey")
          .analysisApiKey("analysisApiKey")
          .quotaProvider(QuotaProvider.SHADOW)
          .build();

  private final List<String> replayedKeys = new ArrayList<>();
  private final BiFunction<AnalysisProjectApi, String, AnalysisProject> registration =
      (api, apiKey) -> {
        replayedKeys.add(apiKey);
        return api.get(apiKey, "key");
      };

  @Test
  void a_shadowed_registration_is_replayed_on_analysis_with_its_own_key() {
    when(analysisApi.get("analysisApiKey", "key")).thenReturn(dashboardProject);

    subject.compareRegistration(shadowed, "subject", dashboardProject, registration);

    assertEquals(List.of("analysisApiKey"), replayedKeys);
    verify(analysisApi).get("analysisApiKey", "key");
  }

  @Test
  void a_difference_between_the_two_answers_changes_nothing() {
    when(analysisApi.get("analysisApiKey", "key"))
        .thenReturn(new AnalysisProject("key", true, false, false, List.of(), 0L, false));

    assertDoesNotThrow(
        () -> subject.compareRegistration(shadowed, "subject", dashboardProject, registration));
  }

  @Test
  void an_empty_answer_of_analysis_changes_nothing() {
    assertDoesNotThrow(
        () -> subject.compareRegistration(shadowed, "subject", dashboardProject, registration));
  }

  @Test
  void a_failure_of_analysis_changes_nothing() {
    when(analysisApi.get("analysisApiKey", "key"))
        .thenThrow(new ResourceAccessException("connection refused"));

    assertDoesNotThrow(
        () -> subject.compareRegistration(shadowed, "subject", dashboardProject, registration));
    assertDoesNotThrow(() -> subject.compareCredits(shadowed, "key", "subject", dashboardProject));
  }

  @Test
  void communities_not_in_shadow_are_not_replayed() {
    var onDashboard = CommunityAuthorization.builder().dashboardApiKey("dashboardApiKey").build();
    var onAnalysis =
        CommunityAuthorization.builder()
            .analysisApiKey("analysisApiKey")
            .quotaProvider(QuotaProvider.ANALYSIS)
            .build();

    subject.compareRegistration(onDashboard, "subject", dashboardProject, registration);
    subject.compareRegistration(onAnalysis, "subject", dashboardProject, registration);
    subject.compareCredits(onDashboard, "key", "subject", dashboardProject);

    verifyNoInteractions(analysisApi);
  }

  @Test
  void a_shadowed_community_without_analysis_key_is_not_replayed() {
    var withoutKey =
        CommunityAuthorization.builder()
            .dashboardApiKey("dashboardApiKey")
            .quotaProvider(QuotaProvider.SHADOW)
            .build();
    var blankKey =
        CommunityAuthorization.builder()
            .dashboardApiKey("dashboardApiKey")
            .analysisApiKey(" ")
            .quotaProvider(QuotaProvider.SHADOW)
            .build();

    subject.compareRegistration(withoutKey, "subject", dashboardProject, registration);
    subject.compareCredits(blankKey, "key", "subject", dashboardProject);

    verifyNoInteractions(analysisApi);
  }

  @Test
  void nothing_is_replayed_without_a_dashboard_answer() {
    subject.compareRegistration(shadowed, "subject", null, registration);
    subject.compareCredits(shadowed, "key", "subject", null);

    verify(analysisApi, never()).get(any(), any());
  }

  @Test
  void credits_are_read_on_analysis_with_its_key() {
    when(analysisApi.get("analysisApiKey", "key")).thenReturn(dashboardProject);

    subject.compareCredits(shadowed, "key", "subject", dashboardProject);

    verify(analysisApi).get("analysisApiKey", "key");
  }
}
