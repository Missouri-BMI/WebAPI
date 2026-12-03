/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.ohdsi.webapi.security.authc;

import java.io.IOException;
import java.io.InputStream;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.core.Authentication;
import org.springframework.security.saml2.core.Saml2X509Credential;
import org.springframework.security.saml2.provider.service.authentication.Saml2AuthenticatedPrincipal;
import org.springframework.security.saml2.provider.service.registration.InMemoryRelyingPartyRegistrationRepository;
import org.springframework.security.saml2.provider.service.registration.RelyingPartyRegistration;
import org.springframework.security.saml2.provider.service.registration.RelyingPartyRegistrationRepository;
import org.springframework.security.saml2.provider.service.registration.RelyingPartyRegistrations;
import org.springframework.security.saml2.provider.service.web.Saml2AuthenticationTokenConverter;
import org.springframework.security.web.SecurityFilterChain;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Spring Security configuration for SAML 2.0 single sign-on (MU / Shibboleth).
 *
 * WebAPI 3 kept the {@code security.auth.saml.*} settings and the "SAML" entry in
 * /auth/providers, but dropped the implementation together with Shiro/pac4j. This class
 * provides it again on top of Spring Security's SAML2 service provider, using the same
 * settings and the same URLs as WebAPI 2.x so the IdP registration does not change:
 *
 * <ul>
 *   <li>{@code GET  /user/login/saml}    - starts the login (redirects to the IdP)</li>
 *   <li>{@code POST /user/saml/callback} - assertion consumer service. The path must match
 *       {@code security.auth.saml.callbackUrl}, which must be exactly the ACS URL registered
 *       with the IdP. WebAPI 2.x (pac4j) registered it with a
 *       {@code ?client_name=SAML2Client} suffix, so keep that suffix in the setting.</li>
 *   <li>{@code GET  /user/saml/metadata} - service provider metadata for the IdP</li>
 * </ul>
 *
 * After a successful assertion the flow is the same as for Google/OIDC: the user is
 * created or updated, a session and JWT are issued, and the browser is redirected to
 * {@code security.auth.oauth.callback.ui} with a one-time code that the client redeems
 * at /user/login/otc.
 *
 * The login name is taken from the first non-empty attribute listed in
 * {@code security.auth.saml.loginAttributes} (eduPersonPrincipalName, uid, mail by default).
 * If none is present the login is rejected; the NameID is not used because Shibboleth's
 * transient NameID changes on every login.
 */
@Configuration
@ConditionalOnProperty(prefix = "security.auth.saml", name = "enabled", havingValue = "true")
public class SamlAuthConfig {

  private static final Logger log = LoggerFactory.getLogger(SamlAuthConfig.class);

  /** Registration id; also the last path segment of the login URL (/user/login/saml). */
  static final String REGISTRATION_ID = "saml";
  static final String LOGIN_URI = "/user/login/{registrationId}";
  static final String CALLBACK_URI = "/user/saml/callback";
  static final String METADATA_URI = "/user/saml/metadata";

  private final HttpSecurityShared httpSecurityShared;
  private final LoginService loginService;
  private final OneTimeCodeService oneTimeCodeService;

  @Value("${security.auth.saml.entityId}")
  private String entityId;

  @Value("${security.auth.saml.idpMetadataLocation}")
  private String idpMetadataLocation;

  @Value("${security.auth.saml.callbackUrl}")
  private String callbackUrl;

  @Value("${security.auth.saml.keyManager.keyStoreFile}")
  private String keyStoreFile;

  @Value("${security.auth.saml.keyManager.storePassword}")
  private String keyStorePassword;

  @Value("${security.auth.saml.keyManager.defaultKey}")
  private String keyAlias;

  // Name kept from WebAPI 2.x, where it was the private key password of the default key.
  @Value("${security.auth.saml.keyManager.passwords.arachnenetwork:}")
  private String keyPassword;

  // eduPersonPrincipalName, then uid, then mail (friendly name and urn:oid name of each).
  @Value("${security.auth.saml.loginAttributes:eduPersonPrincipalName,urn:oid:1.3.6.1.4.1.5923.1.1.1.6,"
      + "uid,urn:oid:0.9.2342.19200300.100.1.1,mail,urn:oid:0.9.2342.19200300.100.1.3}")
  private List<String> loginAttributes;

  @Value("${security.auth.saml.nameAttributes:displayName,urn:oid:2.16.840.1.113730.3.1.241}")
  private List<String> nameAttributes;

  @Value("${security.auth.oauth.callback.ui}")
  private String callbackUi;

  public SamlAuthConfig(
      HttpSecurityShared httpSecurityShared,
      LoginService loginService,
      OneTimeCodeService oneTimeCodeService) {
    this.httpSecurityShared = httpSecurityShared;
    this.loginService = loginService;
    this.oneTimeCodeService = oneTimeCodeService;
  }

  /**
   * Describes this service provider and the identity provider it trusts.
   * IdP endpoints and signing certificates come from the IdP metadata file; our signing
   * and decryption key comes from the configured keystore.
   */
  @Bean
  public RelyingPartyRegistrationRepository samlRelyingPartyRegistrationRepository(ResourceLoader resourceLoader)
      throws Exception {
    KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
    Resource keyStoreResource = resourceLoader.getResource(keyStoreFile);
    try (InputStream in = keyStoreResource.getInputStream()) {
      keyStore.load(in, keyStorePassword.toCharArray());
    }
    String effectiveKeyPassword = keyPassword == null || keyPassword.isBlank() ? keyStorePassword : keyPassword;
    PrivateKey privateKey = (PrivateKey) keyStore.getKey(keyAlias, effectiveKeyPassword.toCharArray());
    X509Certificate certificate = (X509Certificate) keyStore.getCertificate(keyAlias);
    if (privateKey == null || certificate == null) {
      throw new IllegalStateException(
          "SAML: key alias '" + keyAlias + "' not found in keystore " + keyStoreFile);
    }

    RelyingPartyRegistration registration = RelyingPartyRegistrations
        .fromMetadataLocation(idpMetadataLocation)
        .registrationId(REGISTRATION_ID)
        .entityId(entityId)
        .assertionConsumerServiceLocation(callbackUrl)
        .signingX509Credentials(c -> c.add(Saml2X509Credential.signing(privateKey, certificate)))
        .decryptionX509Credentials(c -> c.add(Saml2X509Credential.decryption(privateKey, certificate)))
        .build();

    log.info("SAML: enabled. entityId={}, acs={}, idp={}",
        registration.getEntityId(),
        registration.getAssertionConsumerServiceLocation(),
        registration.getAssertingPartyMetadata().getEntityId());

    return new InMemoryRelyingPartyRegistrationRepository(registration);
  }

  /**
   * SecurityFilterChain for SAML login. Only handles the three SAML URLs; everything
   * else falls through to the JWT API chain.
   */
  @Bean
  @Order(2)
  public SecurityFilterChain samlAuthChain(
      HttpSecurity http,
      RelyingPartyRegistrationRepository samlRelyingPartyRegistrationRepository) throws Exception {
    httpSecurityShared.configureDefaults(http);

    // The SAML URLs are full-page browser navigations, not API calls from the Atlas origin.
    // The IdP delivers the assertion with a cross-site form POST whose Origin header is the
    // IdP (or "null"), which the shared CORS filter rejects with 403 "Invalid CORS request".
    // The assertion's signature is what authenticates that request, so no CORS check here.
    http.cors(AbstractHttpConfigurer::disable);

    // The callback path is fixed (/user/saml/callback; any query string such as
    // ?client_name=SAML2Client is ignored when matching) and carries no registration id,
    // so responses are always matched to our single registration.
    Saml2AuthenticationTokenConverter responseConverter = new Saml2AuthenticationTokenConverter(
        (request, registrationId) -> samlRelyingPartyRegistrationRepository.findByRegistrationId(REGISTRATION_ID));

    http
        .securityMatcher("/user/login/" + REGISTRATION_ID, CALLBACK_URI, METADATA_URI)
        .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
        .saml2Login(saml -> saml
            .relyingPartyRegistrationRepository(samlRelyingPartyRegistrationRepository)
            .authenticationRequestUri(LOGIN_URI)
            .loginProcessingUrl(CALLBACK_URI)
            .authenticationConverter(responseConverter)
            .successHandler(this::handleSamlSuccess)
            .failureHandler((req, res, ex) -> {
              log.warn("SAML: Authentication failed: {}", ex.getMessage());
              res.sendRedirect(callbackUi + "?error=saml_failed");
            }))
        .saml2Metadata(metadata -> metadata.metadataUrl(METADATA_URI));
    return http.build();
  }

  /**
   * Handle a validated SAML assertion: resolve the login name, create the WebAPI
   * session + JWT, and hand the JWT to the client through a one-time code.
   */
  private void handleSamlSuccess(HttpServletRequest request,
                                 HttpServletResponse response,
                                 Authentication authentication) throws IOException {
    Saml2AuthenticatedPrincipal principal = (Saml2AuthenticatedPrincipal) authentication.getPrincipal();

    String login = firstAttribute(principal, loginAttributes);
    if (login == null) {
      // Do not fall back to the NameID: Shibboleth sends a transient one, a long random value
      // that changes on every login, so it would create a new user each time (and does not
      // fit SEC_USER.LOGIN). Attribute names are logged so the right one can be configured.
      log.error("SAML: none of the login attributes {} are in the assertion; attributes released by the IdP: {}. "
          + "Set security.auth.saml.loginAttributes to one of them, or ask the IdP to release one.",
          loginAttributes, principal.getAttributes().keySet());
      response.sendRedirect(callbackUi + "?error=saml_no_login_attribute");
      return;
    }
    String name = firstNonBlank(firstAttribute(principal, nameAttributes), login);

    log.info("SAML: Authenticated user {}", login);

    AuthenticatedLogin authenticatedLogin = AuthenticatedLogin.builder()
        .login(login)
        .name(name)
        .origin(UserOrigin.SAML)
        .originAuthentication(authentication)
        .build();

    LoginService.Result result = loginService.onSuccess(authenticatedLogin);

    UUID otc = oneTimeCodeService.generateCode(
        result.login(),
        UserOrigin.SAML,
        result.jwt());

    // The HTTP session only carried the SAML request between redirect and callback.
    HttpSession session = request.getSession(false);
    if (session != null) {
      session.invalidate();
    }
    response.sendRedirect(callbackUi + "?code=" + otc);
  }

  private static String firstAttribute(Saml2AuthenticatedPrincipal principal, List<String> attributeNames) {
    for (String attributeName : attributeNames) {
      Object value = principal.getFirstAttribute(attributeName.trim());
      if (value != null && !value.toString().isBlank()) {
        return value.toString();
      }
    }
    return null;
  }

  private static String firstNonBlank(String... values) {
    for (String v : values) {
      if (v != null && !v.isBlank()) return v;
    }
    return null;
  }
}
