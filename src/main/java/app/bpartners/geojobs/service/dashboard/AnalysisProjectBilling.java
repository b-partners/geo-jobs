package app.bpartners.geojobs.service.dashboard;

import app.bpartners.geojobs.model.exception.DashboardUnavailableException;
import app.bpartners.geojobs.model.exception.PaymentRequiredException;
import app.bpartners.geojobs.repository.CommunityAuthorizationRepository;
import app.bpartners.geojobs.repository.model.community.CommunityAuthorization;
import app.bpartners.geojobs.service.dashboard.component.AnalysisProject;
import java.util.function.BiFunction;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;

@Slf4j
@Component
public class AnalysisProjectBilling {
  private final AnalysisProjectApi dashboardApi;
  private final AnalysisProjectApi analysisApi;
  private final QuotaShadow quotaShadow;
  private final CommunityAuthorizationRepository communityAuthorizationRepository;

  public AnalysisProjectBilling(
      @Qualifier("dashboardAnalysisProjectApi") AnalysisProjectApi dashboardApi,
      @Qualifier("analysisServiceProjectApi") AnalysisProjectApi analysisApi,
      QuotaShadow quotaShadow,
      CommunityAuthorizationRepository communityAuthorizationRepository) {
    this.dashboardApi = dashboardApi;
    this.analysisApi = analysisApi;
    this.quotaShadow = quotaShadow;
    this.communityAuthorizationRepository = communityAuthorizationRepository;
  }

  public static boolean isBilled(CommunityAuthorization community) {
    var apiKey = apiKeyOf(community);
    return apiKey != null && !apiKey.isBlank();
  }

  private static String apiKeyOf(CommunityAuthorization community) {
    return switch (community.getQuotaProvider()) {
      case DASHBOARD, SHADOW -> community.getDashboardApiKey();
      case ANALYSIS -> community.getAnalysisApiKey();
    };
  }

  private AnalysisProjectApi apiOf(CommunityAuthorization community) {
    return switch (community.getQuotaProvider()) {
      case DASHBOARD, SHADOW -> dashboardApi;
      case ANALYSIS -> analysisApi;
    };
  }

  public boolean register(
      CommunityAuthorization community,
      String subject,
      BiFunction<AnalysisProjectApi, String, AnalysisProject> registration) {
    if (!isBilled(community)) {
      return false;
    }
    AnalysisProject registered;
    try {
      registered = registration.apply(apiOf(community), apiKeyOf(community));
    } catch (HttpClientErrorException e) {
      if (!HttpStatus.PAYMENT_REQUIRED.equals(e.getStatusCode())) {
        throw e;
      }
      log.error(
          "{} delivered but not billed, insufficient credits on {}",
          subject,
          community.getQuotaProvider());
      return false;
    } catch (RestClientException e) {
      throw new DashboardUnavailableException(e);
    }
    quotaShadow.compareRegistration(community, subject, registered, registration);
    return true;
  }

  public void checkCredits(
      String communityOwnerId, String projectKey, String subject, String action) {
    if (communityOwnerId == null) {
      return;
    }
    var community = communityAuthorizationRepository.findById(communityOwnerId).orElse(null);
    if (community == null || !isBilled(community)) {
      return;
    }

    var project = retrieveProject(community, projectKey, subject);
    if (project == null) {
      return;
    }
    quotaShadow.compareCredits(community, projectKey, subject, project);
    if (project.creditsSufficient() == null) {
      log.warn(
          "{} gave no credit balance for the project of {}", community.getQuotaProvider(), subject);
      return;
    }
    if (!project.creditsSufficient()) {
      throw new PaymentRequiredException(
          "Not enough analysis credits to "
              + action
              + ", "
              + project.creditCost()
              + " credit(s) required. Please, buy credits on dashboard to access to this API.");
    }
  }

  private AnalysisProject retrieveProject(
      CommunityAuthorization community, String projectKey, String subject) {
    try {
      return apiOf(community).get(apiKeyOf(community), projectKey);
    } catch (RuntimeException e) {
      log.warn("Unable to check credits before {}", subject, e);
      return null;
    }
  }
}
