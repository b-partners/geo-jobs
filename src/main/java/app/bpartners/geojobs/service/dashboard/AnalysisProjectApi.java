package app.bpartners.geojobs.service.dashboard;

import app.bpartners.geojobs.service.dashboard.component.AnalysisProject;
import app.bpartners.geojobs.service.dashboard.component.Register2d;
import app.bpartners.geojobs.service.dashboard.component.Register3d;

public interface AnalysisProjectApi {
  AnalysisProject register2d(String apiKey, String projectKey, Register2d register2d);

  AnalysisProject register3d(String apiKey, String projectKey, Register3d register3d);

  AnalysisProject get(String apiKey, String projectKey);
}
