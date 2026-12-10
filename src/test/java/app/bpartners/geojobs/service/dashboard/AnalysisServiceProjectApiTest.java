package app.bpartners.geojobs.service.dashboard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpMethod.PUT;
import static org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import app.bpartners.geojobs.service.dashboard.component.DetectionInitiator;
import app.bpartners.geojobs.service.dashboard.component.Register2d;
import app.bpartners.geojobs.service.dashboard.component.Register3d;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestTemplate;

class AnalysisServiceProjectApiTest {
  static final String BASE_URL = "https://analysis.example.com";
  static final String API_KEY = "analysisApiKey";
  static final String BILLED_PROJECT =
      """
      {"projectKey":"key","phase":"IN_PROGRESS","analysis2dDatetime":"2026-01-01T00:00:00Z",
       "model3dDatetime":null,"quotaConsumed":true,"quotaCost":0,"quotaSufficient":true,
       "remainingSteps":["MODEL_3D"],"creationDatetime":"2026-01-01T00:00:00Z","extra":1}
      """;

  RestTemplate restTemplate = DashboardAnalysisProjectApi.strictlyEncodingRestTemplate();
  MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
  AnalysisServiceProjectApi subject = new AnalysisServiceProjectApi(BASE_URL, restTemplate);

  private void expect(HttpMethod httpMethod, String path, String response) {
    server
        .expect(requestTo(URI.create(BASE_URL + path)))
        .andExpect(method(httpMethod))
        .andExpect(header("x-api-key", API_KEY))
        .andRespond(withSuccess(response, APPLICATION_JSON));
  }

  @Test
  void get_a_project_in_the_shape_of_the_dashboard() {
    expect(GET, "/v1/projects/v1%3Aabc123", BILLED_PROJECT);

    var actual = subject.get(API_KEY, "v1:abc123");

    assertEquals("key", actual.projectKey());
    assertTrue(actual.analysis2dDone());
    assertFalse(actual.model3dDone());
    assertTrue(actual.creditConsumed());
    assertEquals(List.of("MODEL_3D"), actual.remainingSteps());
    assertEquals(0L, actual.creditCost());
    assertTrue(actual.creditsSufficient());
    server.verify();
  }

  @Test
  void an_unknown_project_is_a_draft_priced_by_the_quota() {
    server
        .expect(requestTo(URI.create(BASE_URL + "/v1/projects/new")))
        .andRespond(withStatus(NOT_FOUND));
    expect(GET, "/v1/quota", "{\"balance\":2,\"costPerProject\":1,\"unlimited\":false}");

    var actual = subject.get(API_KEY, "new");

    assertEquals("new", actual.projectKey());
    assertFalse(actual.analysis2dDone());
    assertFalse(actual.model3dDone());
    assertFalse(actual.creditConsumed());
    assertEquals(List.of("ANALYSIS_2D", "MODEL_3D"), actual.remainingSteps());
    assertEquals(1L, actual.creditCost());
    assertTrue(actual.creditsSufficient());
    server.verify();
  }

  @Test
  void an_unknown_project_is_not_sufficient_when_the_balance_cannot_pay_it() {
    server
        .expect(requestTo(URI.create(BASE_URL + "/v1/projects/new")))
        .andRespond(withStatus(NOT_FOUND));
    expect(GET, "/v1/quota", "{\"balance\":0,\"costPerProject\":1,\"unlimited\":false}");

    var actual = subject.get(API_KEY, "new");

    assertFalse(actual.creditsSufficient());
    assertEquals(1L, actual.creditCost());
  }

  @Test
  void an_unknown_project_of_an_unlimited_consumer_is_free() {
    server
        .expect(requestTo(URI.create(BASE_URL + "/v1/projects/new")))
        .andRespond(withStatus(NOT_FOUND));
    expect(GET, "/v1/quota", "{\"balance\":null,\"costPerProject\":1,\"unlimited\":true}");

    var actual = subject.get(API_KEY, "new");

    assertTrue(actual.creditsSufficient());
    assertEquals(0L, actual.creditCost());
  }

  @Test
  void register_2d_puts_the_reference_and_the_description_as_metadata() {
    server
        .expect(requestTo(URI.create(BASE_URL + "/v1/projects/detection%3Ad1/2d")))
        .andExpect(method(PUT))
        .andExpect(header("x-api-key", API_KEY))
        .andExpect(
            content()
                .json(
                    """
                    {"externalReference":"ref","metadata":{
                      "address":"1 rue de la Paix","detectionIdentifier":"d1",
                      "creationDatetime":"2026-01-01T00:00:00Z",
                      "initiatorName":"name","initiatorEmail":"a@b.co"}}
                    """,
                    true))
        .andRespond(withSuccess(BILLED_PROJECT, APPLICATION_JSON));

    var actual =
        subject.register2d(
            API_KEY,
            "detection:d1",
            new Register2d(
                "d1",
                "zone",
                "1 rue de la Paix",
                Instant.parse("2026-01-01T00:00:00Z"),
                new DetectionInitiator("name", "a@b.co", null),
                "ref"));

    assertTrue(actual.creditConsumed());
    server.verify();
  }

  @Test
  void register_3d_puts_the_external_reference_of_the_request() {
    server
        .expect(requestTo(URI.create(BASE_URL + "/v1/projects/city-json%3Arequest/3d")))
        .andExpect(method(PUT))
        .andExpect(
            content()
                .json("{\"externalReference\":null,\"metadata\":{\"address\":\"address\"}}", true))
        .andRespond(withSuccess(BILLED_PROJECT, APPLICATION_JSON));

    subject.register3d(API_KEY, "city-json:request", new Register3d("address"));

    server.verify();
  }

  @Test
  void project_key_cannot_add_path_segments_or_alter_the_query() {
    expect(PUT, "/v1/projects/a%2F..%2F..%2Fother/3d", BILLED_PROJECT);
    expect(GET, "/v1/projects/key%3Fadmin%3Dtrue%23frag", BILLED_PROJECT);

    subject.register3d(API_KEY, "a/../../other", new Register3d(null));
    subject.get(API_KEY, "key?admin=true#frag");

    server.verify();
  }

  @Test
  void project_key_must_be_a_real_segment() {
    assertThrows(IllegalArgumentException.class, () -> subject.get(API_KEY, ".."));
    assertThrows(IllegalArgumentException.class, () -> subject.get(API_KEY, "."));
    assertThrows(IllegalArgumentException.class, () -> subject.get(API_KEY, " "));
    assertThrows(IllegalArgumentException.class, () -> subject.get(API_KEY, null));
  }

  @Test
  void a_server_error_is_not_taken_for_an_unknown_project() {
    server
        .expect(requestTo(URI.create(BASE_URL + "/v1/projects/key")))
        .andRespond(withStatus(INTERNAL_SERVER_ERROR));

    assertThrows(HttpServerErrorException.class, () -> subject.get(API_KEY, "key"));
  }

  @Test
  void a_description_without_address_sends_no_metadata_and_a_long_value_is_cut() {
    server
        .expect(requestTo(URI.create(BASE_URL + "/v1/projects/k/3d")))
        .andExpect(content().json("{\"externalReference\":null}", true))
        .andRespond(withSuccess(BILLED_PROJECT, APPLICATION_JSON));
    server
        .expect(requestTo(URI.create(BASE_URL + "/v1/projects/k/3d")))
        .andExpect(
            content()
                .json(
                    "{\"externalReference\":null,\"metadata\":{\"address\":\""
                        + "a".repeat(512)
                        + "\"}}",
                    true))
        .andRespond(withSuccess(BILLED_PROJECT, APPLICATION_JSON));

    subject.register3d(API_KEY, "k", new Register3d(" "));
    subject.register3d(API_KEY, "k", new Register3d("a".repeat(600)));

    server.verify();
  }
}
