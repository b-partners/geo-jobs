package app.bpartners.geojobs.service.dashboard;

import static app.bpartners.geojobs.service.dashboard.ApiConfiguration.API_KEY_HEADER;
import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpMethod.PUT;

import app.bpartners.geojobs.service.dashboard.component.AnalysisProject;
import app.bpartners.geojobs.service.dashboard.component.Register2d;
import app.bpartners.geojobs.service.dashboard.component.Register3d;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.time.Instant;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

/**
 * The projects and the quota of a consumer, kept by the analysis api. The key is the one of the
 * consumer in the analysis api, which identifies it: no user id is looked up.
 *
 * <p>Answers are given in the shape of the dashboard's: a project the analysis api does not know
 * yet is a draft whose cost and sufficiency come from the quota of the consumer.
 */
@Component
public class AnalysisServiceProjectApi implements AnalysisProjectApi {
  private static final String PROJECT_PATH = "/v1/projects/{projectKey}";
  private static final String ANALYSIS_2D_PATH = PROJECT_PATH + "/2d";
  private static final String MODEL_3D_PATH = PROJECT_PATH + "/3d";
  private static final String QUOTA_PATH = "/v1/quota";
  private static final List<String> ALL_STEPS = List.of("ANALYSIS_2D", "MODEL_3D");
  private final RestTemplate restTemplate;
  private final String analysisApiUrl;

  @Autowired
  public AnalysisServiceProjectApi(@Value("${analysis.api.url:}") String analysisApiUrl) {
    this(analysisApiUrl, DashboardAnalysisProjectApi.strictlyEncodingRestTemplate());
  }

  AnalysisServiceProjectApi(String analysisApiUrl, RestTemplate restTemplate) {
    this.analysisApiUrl = analysisApiUrl;
    this.restTemplate = restTemplate;
  }

  @Override
  public AnalysisProject register2d(String apiKey, String projectKey, Register2d register2d) {
    return toDashboardShape(
        exchange(
            apiKey,
            PUT,
            ANALYSIS_2D_PATH,
            projectKey,
            new RegisterStep(register2d.externalReference()),
            Project.class));
  }

  @Override
  public AnalysisProject register3d(String apiKey, String projectKey, Register3d register3d) {
    return toDashboardShape(
        exchange(
            apiKey,
            PUT,
            MODEL_3D_PATH,
            projectKey,
            new RegisterStep(register3d.externalReference()),
            Project.class));
  }

  @Override
  public AnalysisProject get(String apiKey, String projectKey) {
    try {
      return toDashboardShape(exchange(apiKey, GET, PROJECT_PATH, projectKey, null, Project.class));
    } catch (HttpClientErrorException.NotFound e) {
      return draft(projectKey, exchange(apiKey, GET, QUOTA_PATH, null, null, Quota.class));
    }
  }

  private <T> T exchange(
      String apiKey,
      HttpMethod method,
      String pathTemplate,
      String projectKey,
      Object body,
      Class<T> responseType) {
    var headers = new HttpHeaders();
    headers.add(API_KEY_HEADER, apiKey);
    var request = new HttpEntity<>(body, headers);
    var url = analysisApiUrl + pathTemplate;
    if (pathTemplate.contains("{projectKey}")) {
      requireValid(projectKey);
      return restTemplate.exchange(url, method, request, responseType, projectKey).getBody();
    }
    return restTemplate.exchange(url, method, request, responseType).getBody();
  }

  private static void requireValid(String projectKey) {
    if (projectKey == null
        || projectKey.isBlank()
        || ".".equals(projectKey)
        || "..".equals(projectKey)) {
      throw new IllegalArgumentException("Invalid analysis project key");
    }
  }

  private static AnalysisProject toDashboardShape(Project project) {
    return new AnalysisProject(
        project.projectKey(),
        project.analysis2dDatetime() != null,
        project.model3dDatetime() != null,
        project.quotaConsumed(),
        project.remainingSteps(),
        project.quotaCost(),
        project.quotaSufficient());
  }

  private static AnalysisProject draft(String projectKey, Quota quota) {
    var unlimited = quota.unlimited();
    return new AnalysisProject(
        projectKey,
        false,
        false,
        false,
        ALL_STEPS,
        unlimited ? 0L : quota.costPerProject(),
        unlimited || quota.balance() >= quota.costPerProject());
  }

  private record RegisterStep(String externalReference) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  private record Project(
      String projectKey,
      Instant analysis2dDatetime,
      Instant model3dDatetime,
      boolean quotaConsumed,
      Long quotaCost,
      Boolean quotaSufficient,
      List<String> remainingSteps) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  private record Quota(Long balance, long costPerProject, boolean unlimited) {}
}
