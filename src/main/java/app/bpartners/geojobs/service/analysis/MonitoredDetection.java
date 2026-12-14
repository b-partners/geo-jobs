package app.bpartners.geojobs.service.analysis;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;

/** A 2D detection or a 3D model reported to the analysis api for the consumer that made it. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record MonitoredDetection(
    String consumerId,
    Type type,
    String projectKey,
    String externalReference,
    String address,
    String zone,
    Instant creationDatetime) {
  public enum Type {
    DETECTION_2D,
    MODEL_3D
  }
}
