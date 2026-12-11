package app.bpartners.geojobs.endpoint.rest.security.authenticator;

import app.bpartners.geojobs.endpoint.rest.security.authorizer.CommunityUserSubscriptionAuthorizer;
import app.bpartners.geojobs.endpoint.rest.security.model.Authority;
import app.bpartners.geojobs.endpoint.rest.security.model.Principal;
import app.bpartners.geojobs.repository.CommunityAuthorizationRepository;
import app.bpartners.geojobs.repository.model.community.CommunityAuthorization;
import java.util.HashSet;
import java.util.Objects;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Component;

@Component
public class ApiKeyAuthenticator implements UsernamePasswordAuthenticator {
  public static final String API_KEY_HEADER = "x-api-key";
  private final CommunityAuthorizationRepository caRepository;
  private final CommunityUserSubscriptionAuthorizer communityUserSubscriptionAuthorizer;

  public ApiKeyAuthenticator(
      CommunityAuthorizationRepository communityAuthorizationRepository,
      CommunityUserSubscriptionAuthorizer communityUserSubscriptionAuthorizer) {
    this.caRepository = communityAuthorizationRepository;
    this.communityUserSubscriptionAuthorizer = communityUserSubscriptionAuthorizer;
  }

  @Override
  public UserDetails retrieveUser(
      String username, UsernamePasswordAuthenticationToken usernamePasswordAuthenticationToken) {
    String candidateApiKey = getApiKeyFromHeader(usernamePasswordAuthenticationToken);
    HashSet<Authority> authorities = getAuthorities(candidateApiKey);
    if (!authorities.isEmpty()) {
      return new Principal(candidateApiKey, authorities);
    }
    throw new BadCredentialsException("Bad credentials");
  }

  private HashSet<Authority> getAuthorities(String candidateApiKey) {
    if (candidateApiKey == null || candidateApiKey.isBlank()) {
      throw new BadCredentialsException("Bad credentials: api key missing");
    }
    HashSet<Authority> authorities = new HashSet<>();
    var authorization =
        caRepository
            .findByApiKey(candidateApiKey)
            .orElseThrow(() -> new BadCredentialsException("Bad credentials: api key unknown"));
    if (authorization.isApiKeyRevoked()) {
      throw new BadCredentialsException("Bad credentials: access revoked");
    }
    if (isRevoked(authorization, candidateApiKey)) {
      throw new BadCredentialsException("Bad credentials: api key revoked");
    }
    // communityUserSubscriptionAuthorizer.accept(authenticatedCommunity); TODO: uncomment
    authorities.add(new Authority(authorization.getRole()));
    return authorities;
  }

  private static boolean isRevoked(CommunityAuthorization authorization, String apiKey) {
    var revokedApiKeys = authorization.getRevokedApiKeys();
    return revokedApiKeys != null
        && revokedApiKeys.stream()
            .anyMatch(revoked -> apiKey.equals(revoked.getRevokedApiKeyValue()));
  }

  private String getApiKeyFromHeader(
      UsernamePasswordAuthenticationToken usernamePasswordAuthenticationToken) {
    Object tokenObject = usernamePasswordAuthenticationToken.getCredentials();
    if (!(tokenObject instanceof String)
        || !Objects.equals(usernamePasswordAuthenticationToken.getName(), API_KEY_HEADER)) {
      return null;
    }
    return ((String) tokenObject);
  }
}
