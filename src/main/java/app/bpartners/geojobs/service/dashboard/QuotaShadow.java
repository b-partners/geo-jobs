package app.bpartners.geojobs.service.dashboard;

import static app.bpartners.geojobs.repository.model.community.QuotaProvider.SHADOW;

import app.bpartners.geojobs.repository.model.community.CommunityAuthorization;
import app.bpartners.geojobs.service.dashboard.component.AnalysisProject;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * Replays on the analysis api what the dashboard just did for a community in shadow mode, and logs
 * the differences. The answers of the analysis api never change the outcome.
 */
@Slf4j
@Component
public class QuotaShadow {
  private final AnalysisProjectApi analysisApi;

  public QuotaShadow(@Qualifier("analysisServiceProjectApi") AnalysisProjectApi analysisApi) {
    this.analysisApi = analysisApi;
  }

  public void compareRegistration(
      CommunityAuthorization community,
      String subject,
      AnalysisProject dashboardProject,
      BiFunction<AnalysisProjectApi, String, AnalysisProject> registration) {
    if (!isShadowed(community) || dashboardProject == null) {
      return;
    }
    compare(
        subject,
        dashboardProject,
        () -> registration.apply(analysisApi, community.getAnalysisApiKey()));
  }

  public void compareCredits(
      CommunityAuthorization community,
      String projectKey,
      String subject,
      AnalysisProject dashboardProject) {
    if (!isShadowed(community) || dashboardProject == null) {
      return;
    }
    compare(
        subject,
        dashboardProject,
        () -> analysisApi.get(community.getAnalysisApiKey(), projectKey));
  }

  private static boolean isShadowed(CommunityAuthorization community) {
    return SHADOW.equals(community.getQuotaProvider())
        && community.getAnalysisApiKey() != null
        && !community.getAnalysisApiKey().isBlank();
  }

  private static void compare(
      String subject, AnalysisProject dashboardProject, Supplier<AnalysisProject> analysisCall) {
    try {
      var analysisProject = analysisCall.get();
      if (isSameState(dashboardProject, analysisProject)) {
        log.info("Quota shadow match on {}", subject);
        return;
      }
      log.warn(
          "Quota shadow mismatch on {}: dashboard={} analysis={}",
          subject,
          dashboardProject,
          analysisProject);
    } catch (RuntimeException e) {
      log.warn("Quota shadow call failed on {}", subject, e);
    }
  }

  private static boolean isSameState(AnalysisProject dashboard, AnalysisProject analysis) {
    return analysis != null
        && dashboard.analysis2dDone() == analysis.analysis2dDone()
        && dashboard.model3dDone() == analysis.model3dDone()
        && dashboard.creditConsumed() == analysis.creditConsumed()
        && Objects.equals(dashboard.creditsSufficient(), analysis.creditsSufficient());
  }
}
