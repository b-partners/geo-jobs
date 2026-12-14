package app.bpartners.geojobs.service;

import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import app.bpartners.geojobs.model.exception.NotFoundException;
import app.bpartners.geojobs.repository.CityJSONRequestRepository;
import app.bpartners.geojobs.repository.model.cityjson.CityJSONRequest;
import app.bpartners.geojobs.service.analysis.AnalysisMonitoringApi;
import app.bpartners.geojobs.service.analysis.MonitoredDetection;
import app.bpartners.geojobs.service.analysis.ProjectKeyResolver;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ThreeDTrackingRegisterTest {
  private final AnalysisMonitoringApi analysisMonitoringApi = mock(AnalysisMonitoringApi.class);
  private final CityJSONRequestRepository repository = mock(CityJSONRequestRepository.class);
  private final ProjectKeyResolver projectKeyResolver = mock(ProjectKeyResolver.class);
  private final ThreeDTrackingRegister subject =
      new ThreeDTrackingRegister(analysisMonitoringApi, repository, projectKeyResolver);

  @Test
  void reports_the_model_for_the_consumer_that_launched_it() {
    var communityId = randomUUID().toString();
    var consumerId = randomUUID().toString();
    var request =
        CityJSONRequest.builder()
            .id(randomUUID().toString())
            .analysisConsumerId(consumerId)
            .externalReference("ref")
            .build();
    when(repository.findByIdAndCommunityOwnerId(request.getId(), communityId))
        .thenReturn(Optional.of(request));
    when(projectKeyResolver.of(request)).thenReturn("v1:key");

    subject.accept(request.getId(), communityId);

    var captor = ArgumentCaptor.forClass(MonitoredDetection.class);
    verify(analysisMonitoringApi).record(eq(request.getId()), captor.capture());
    assertEquals(consumerId, captor.getValue().consumerId());
    assertEquals(MonitoredDetection.Type.MODEL_3D, captor.getValue().type());
    assertEquals("v1:key", captor.getValue().projectKey());
    assertEquals("ref", captor.getValue().externalReference());
  }

  @Test
  void reports_nothing_when_the_model_was_not_launched_through_analysis() {
    var communityId = randomUUID().toString();
    var request = CityJSONRequest.builder().id(randomUUID().toString()).build();
    when(repository.findByIdAndCommunityOwnerId(request.getId(), communityId))
        .thenReturn(Optional.of(request));

    subject.accept(request.getId(), communityId);

    verifyNoInteractions(analysisMonitoringApi);
  }

  @Test
  void fails_when_the_request_is_unknown() {
    var requestId = randomUUID().toString();
    when(repository.findByIdAndCommunityOwnerId(requestId, null)).thenReturn(Optional.empty());

    assertThrows(NotFoundException.class, () -> subject.accept(requestId, null));
  }
}
