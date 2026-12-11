package app.bpartners.geojobs.endpoint.rest.mapper;

import static app.bpartners.geojobs.endpoint.rest.model.CreateApiKey.ConsumerTypeEnum.INSURANCE;
import static app.bpartners.geojobs.endpoint.rest.model.ModelName.TOITURE;
import static app.bpartners.geojobs.endpoint.rest.security.model.Authority.Role.ROLE_INSURANCE;
import static app.bpartners.geojobs.repository.model.SurfaceUnit.SQUARE_METER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;

import app.bpartners.geojobs.endpoint.rest.controller.v1.mapper.ApiKeyMapper;
import app.bpartners.geojobs.endpoint.rest.model.*;
import app.bpartners.geojobs.repository.model.community.CommunityAuthorization;
import app.bpartners.geojobs.repository.model.community.CommunityAuthorizationApiKey;
import app.bpartners.geojobs.repository.model.community.CommunityAuthorizedZone;
import app.bpartners.geojobs.repository.model.community.QuotaProvider;
import app.bpartners.geojobs.validator.CreateApiKeyValidator;
import java.util.List;
import org.junit.jupiter.api.Test;

class ApiKeyMapperTest {

  CreateApiKeyValidator createApiKeyValidatorMock = mock(CreateApiKeyValidator.class);
  ApiKeyMapper subject = new ApiKeyMapper(createApiKeyValidatorMock);

  @Test
  void map_api_key_rest_from_detectable_object_model_to_domain() {
    doNothing().when(createApiKeyValidatorMock).accept(any());

    var actual =
        subject.toCommunityAuthorization(
            List.of(
                new CreateApiKey()
                    .consumerName("consumerName")
                    .consumerEmail("consumer@email.com")
                    .maxSurface(null)
                    .authorizedZones(
                        List.of(new AuthorizedZone().name("zoneName").zone(new MultiPolygon())))
                    .detectableObjectModel(new DetectableObjectModel().modelName(TOITURE))
                    .detectableObjectTypes(null)
                    .consumerType(INSURANCE)));

    assertEquals(1, actual.size());

    var communityAuthorizationId = actual.getFirst().getId();
    assertEquals(
        CommunityAuthorization.builder()
            .id(communityAuthorizationId)
            .apiKey(actual.getFirst().getApiKey())
            .apiKeys(actual.getFirst().getApiKeys())
            .name("consumerName")
            .email("consumer@email.com")
            .maxSurfaceUnit(SQUARE_METER)
            .authorizedZones(
                List.of(
                    CommunityAuthorizedZone.builder()
                        .id(actual.getFirst().getAuthorizedZones().getFirst().getId())
                        .name("zoneName")
                        .multiPolygon(new MultiPolygon())
                        .communityAuthorizationId(communityAuthorizationId)
                        .build()))
            .detectableObjectTypes(null)
            .detectableModels(List.of(TOITURE))
            .role(ROLE_INSURANCE)
            .build(),
        actual.getFirst());
  }

  @Test
  void map_api_key_rest_from_allowed_models_to_domain() {
    doNothing().when(createApiKeyValidatorMock).accept(any());

    var actual =
        subject.toCommunityAuthorization(
            List.of(
                new CreateApiKey()
                    .consumerName("consumerName")
                    .consumerEmail("consumer@email.com")
                    .maxSurface(null)
                    .allowedModels(List.of(new DetectableObjectModel().modelName(TOITURE)))
                    .authorizedZones(
                        List.of(new AuthorizedZone().name("zoneName").zone(new MultiPolygon())))
                    .detectableObjectModel(null)
                    .detectableObjectTypes(null)
                    .consumerType(INSURANCE)));

    assertEquals(1, actual.size());

    var communityAuthorizationId = actual.getFirst().getId();
    assertEquals(
        CommunityAuthorization.builder()
            .id(communityAuthorizationId)
            .apiKey(actual.getFirst().getApiKey())
            .name("consumerName")
            .email("consumer@email.com")
            .maxSurfaceUnit(SQUARE_METER)
            .authorizedZones(
                List.of(
                    CommunityAuthorizedZone.builder()
                        .id(actual.getFirst().getAuthorizedZones().getFirst().getId())
                        .name("zoneName")
                        .multiPolygon(new MultiPolygon())
                        .communityAuthorizationId(communityAuthorizationId)
                        .build()))
            .detectableObjectTypes(null)
            .detectableModels(List.of(TOITURE))
            .role(ROLE_INSURANCE)
            .apiKeys(actual.getFirst().getApiKeys())
            .build(),
        actual.getFirst());
    assertEquals(1, actual.getFirst().getApiKeys().size());
    assertEquals(
        CommunityAuthorizationApiKey.builder()
            .id(actual.getFirst().getApiKeys().getFirst().getId())
            .creationDatetime(actual.getFirst().getApiKeys().getFirst().getCreationDatetime())
            .communityOwnerId(communityAuthorizationId)
            .keyValue(actual.getFirst().getApiKey())
            .build(),
        actual.getFirst().getApiKeys().getFirst());
  }

  @Test
  void map_quota_provider_and_analysis_api_key_to_domain() {
    doNothing().when(createApiKeyValidatorMock).accept(any());
    var request =
        new CreateApiKey()
            .consumerName("consumerName")
            .consumerEmail("consumer@email.com")
            .authorizedZones(List.of())
            .detectableObjectModel(new DetectableObjectModel().modelName(TOITURE))
            .consumerType(INSURANCE)
            .analysisApiKey("analysisApiKey");

    var withoutProvider = subject.toCommunityAuthorization(List.of(request)).getFirst();
    var onAnalysis =
        subject
            .toCommunityAuthorization(
                List.of(request.quotaProvider(CreateApiKey.QuotaProviderEnum.ANALYSIS)))
            .getFirst();
    var onDashboard =
        subject
            .toCommunityAuthorization(
                List.of(request.quotaProvider(CreateApiKey.QuotaProviderEnum.DASHBOARD)))
            .getFirst();

    var onShadow =
        subject
            .toCommunityAuthorization(
                List.of(request.quotaProvider(CreateApiKey.QuotaProviderEnum.SHADOW)))
            .getFirst();

    assertEquals(QuotaProvider.SHADOW, onShadow.getQuotaProvider());
    assertEquals("analysisApiKey", withoutProvider.getAnalysisApiKey());
    assertFalse(withoutProvider.hasQuotaProvider());
    assertEquals(QuotaProvider.ANALYSIS, onAnalysis.getQuotaProvider());
    assertEquals(QuotaProvider.DASHBOARD, onDashboard.getQuotaProvider());
    assertTrue(onDashboard.hasQuotaProvider());
  }
}
