package eu.wohlben.qits.auth;

import jakarta.json.JsonString;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.eclipse.microprofile.jwt.JsonWebToken;

/**
 * <b>Which workload a caller is</b>, in the principal grammar of the egress grants (epic qits-2523)
 * and of the workload certificates (epic qits-2626). There is one copy of the grammar, here, so the
 * issuer (qits-certificates) and the acceptor (qits-egress) cannot disagree about it.
 *
 * <h2>From a token's claims ({@link #fromClaims})</h2>
 *
 * <ol>
 *   <li>{@code application:<application>}: a platform service's own client token. Its {@code sub}
 *       is {@code <environment>-<application>}, and its {@code groups} hold both {@code
 *       clients/<sub>} and {@code qits:system}.
 *   <li>Otherwise {@code agent:<agent claim>}, which keeps the token's {@code project} claim: an
 *       agent is granted what its project is.
 *   <li>Otherwise {@code project:<project claim>}.
 *   <li>Otherwise {@code subject:<sub>} ({@code subject:-} when there is no {@code sub}).
 * </ol>
 *
 * <h2>Into and out of a certificate</h2>
 *
 * <p>A workload certificate names its principal in a URI subjectAltName, {@value
 * #PRINCIPAL_URI_PREFIX}{@code <kind>:<name>}. An agent's certificate also names its project, as
 * {@value #PROJECT_URI_PREFIX}{@code <project>}. {@link #fromCertificate} reads only those URIs. The
 * subject CN is never read, so a CN cannot decide who is calling.
 *
 * <p>Stateless: no field of this class holds anything but constants, so it is safe in a native
 * image heap.
 */
public record WorkloadPrincipal(String kind, String name, String project) {

  public static final String APPLICATION = "application";

  public static final String AGENT = "agent";

  public static final String PROJECT = "project";

  public static final String SUBJECT = "subject";

  /** The URI SAN prefix naming a certificate's principal. */
  public static final String PRINCIPAL_URI_PREFIX = "urn:qits:principal:";

  /** The URI SAN prefix naming an agent certificate's project. */
  public static final String PROJECT_URI_PREFIX = "urn:qits:project:";

  /** The extended key usage a client certificate must carry (id-kp-clientAuth). */
  public static final String CLIENT_AUTH = "1.3.6.1.5.5.7.3.2";

  /** The token claim only a person's token carries ({@code cli} or {@code workstation}). */
  static final String CREDENTIAL_TYPE = "credential_type";

  /** subjectAltName type of a uniformResourceIdentifier (RFC 5280). */
  private static final int SAN_URI = 6;

  /**
   * What a name may be in a certificate: an application, an agent id or a project id. Letters,
   * digits, {@code .}, {@code _} and {@code -}, starting with a letter or digit, at most 128.
   * Anything else ({@code *}, a colon, a space) could be read two ways.
   */
  private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");

  /** A principal of no project but the one a {@code project:} principal is. */
  public WorkloadPrincipal(String kind, String name) {
    this(kind, name, PROJECT.equals(kind) ? name : null);
  }

  /** The application this principal is, or null when it is not one. */
  public String application() {
    return APPLICATION.equals(kind) ? name : null;
  }

  /**
   * The project this principal belongs to: a {@code project:} principal's own name, an {@code
   * agent:} principal's {@code project} claim, or null for an application, a subject or an agent
   * without a project.
   */
  @Override
  public String project() {
    return APPLICATION.equals(kind) ? null : project;
  }

  /** {@code <kind>:<name>}, the form the grant table and the audit line use. */
  @Override
  public String toString() {
    return kind + ":" + name;
  }

  /**
   * The URI subjectAltNames a certificate for this principal carries: the principal, then, for an
   * agent with a project, the project.
   */
  public List<String> uris() {
    List<String> uris = new ArrayList<>(2);
    uris.add(PRINCIPAL_URI_PREFIX + kind + ":" + name);
    if (AGENT.equals(kind) && project != null) {
      uris.add(PROJECT_URI_PREFIX + project);
    }
    return List.copyOf(uris);
  }

  // --- from a token -----------------------------------------------------------------------------

  /**
   * Map a validated token's claims to a principal.
   *
   * @param claims the token's claims; a value may be a string, a {@link JsonString}, a collection
   *     or any other iterable of them (a Vert.x {@code JsonArray}, a {@code jakarta.json}
   *     array)
   * @param environment {@code QITS_ENVIRONMENT}, the prefix of every service client's id
   */
  public static WorkloadPrincipal fromClaims(Map<String, ?> claims, String environment) {
    String subject = text(claims.get("sub"));
    List<String> groups = texts(claims.get("groups"));
    String prefix = environment + "-";
    if (subject != null
        && subject.startsWith(prefix)
        && subject.length() > prefix.length()
        && groups.contains("clients/" + subject)
        && groups.contains("qits:system")) {
      return new WorkloadPrincipal(APPLICATION, subject.substring(prefix.length()));
    }
    String agent = text(claims.get(QitsClaims.AGENT));
    String project = text(claims.get(QitsClaims.PROJECT));
    if (agent != null) {
      return new WorkloadPrincipal(AGENT, agent, project);
    }
    if (project != null) {
      return new WorkloadPrincipal(PROJECT, project, project);
    }
    return new WorkloadPrincipal(SUBJECT, subject == null ? "-" : subject);
  }

  /** {@link #fromClaims} over a token quarkus-oidc (or any MicroProfile JWT extension) validated. */
  public static WorkloadPrincipal fromToken(JsonWebToken token, String environment) {
    return fromClaims(claims(token), environment);
  }

  /**
   * Why a token with these claims may NOT have a workload certificate, or null when it may. The
   * reasons are short phrases for an audit line and an error body:
   *
   * <ul>
   *   <li>{@code an exchanged token}: it carries {@code act}, so it speaks for someone else;
   *   <li>{@code a person's token}: it carries {@code credential_type};
   *   <li>{@code no workload principal}: it maps to {@code subject:};
   *   <li>{@code a name unfit for a certificate}: the name or the project breaks {@link #NAME}
   *       ({@code project=*} on a foreign environment's service client, for one).
   * </ul>
   */
  public static String issuanceRefusal(Map<String, ?> claims, String environment) {
    if (claims.get(QitsClaims.ACT) != null) {
      return "an exchanged token";
    }
    if (text(claims.get(CREDENTIAL_TYPE)) != null) {
      return "a person's token";
    }
    WorkloadPrincipal principal = fromClaims(claims, environment);
    if (SUBJECT.equals(principal.kind())) {
      return "no workload principal";
    }
    if (!fit(principal.name()) || (principal.project() != null && !fit(principal.project()))) {
      return "a name unfit for a certificate";
    }
    return null;
  }

  /** {@link #issuanceRefusal} over a validated token. */
  public static String issuanceRefusal(JsonWebToken token, String environment) {
    return issuanceRefusal(claims(token), environment);
  }

  // --- from a certificate -----------------------------------------------------------------------

  /**
   * The principal a client certificate names, or null when it names none. The chain and the
   * validity are the TLS layer's to check; this reads the names:
   *
   * <ul>
   *   <li>its extended key usage holds clientAuth;
   *   <li>exactly one URI subjectAltName starts with {@value #PRINCIPAL_URI_PREFIX}, and it is
   *       {@code application}, {@code agent} or {@code project}, then {@code :}, then a fit name;
   *   <li>at most one {@value #PROJECT_URI_PREFIX} URI, with a fit name. It is the project of an
   *       {@code agent:} principal, and ignored for the others.
   * </ul>
   *
   * The subject CN is never read.
   */
  public static WorkloadPrincipal fromCertificate(X509Certificate certificate) {
    if (certificate == null) {
      return null;
    }
    try {
      List<String> usages = certificate.getExtendedKeyUsage();
      if (usages == null || !usages.contains(CLIENT_AUTH)) {
        return null;
      }
      Collection<List<?>> sans = certificate.getSubjectAlternativeNames();
      if (sans == null) {
        return null;
      }
      List<String> principals = new ArrayList<>(1);
      List<String> projects = new ArrayList<>(1);
      for (List<?> san : sans) {
        if (san.size() < 2
            || !(san.get(0) instanceof Integer type)
            || type != SAN_URI
            || !(san.get(1) instanceof String uri)) {
          continue;
        }
        if (uri.startsWith(PRINCIPAL_URI_PREFIX)) {
          principals.add(uri.substring(PRINCIPAL_URI_PREFIX.length()));
        } else if (uri.startsWith(PROJECT_URI_PREFIX)) {
          projects.add(uri.substring(PROJECT_URI_PREFIX.length()));
        }
      }
      if (principals.size() != 1 || projects.size() > 1) {
        return null;
      }
      String value = principals.get(0);
      int colon = value.indexOf(':');
      if (colon < 0) {
        return null;
      }
      String kind = value.substring(0, colon);
      String name = value.substring(colon + 1);
      if (!fit(name)) {
        return null;
      }
      String project = projects.isEmpty() ? null : projects.get(0);
      if (project != null && !fit(project)) {
        return null;
      }
      return switch (kind) {
        case APPLICATION -> new WorkloadPrincipal(APPLICATION, name);
        case PROJECT -> new WorkloadPrincipal(PROJECT, name);
        case AGENT -> new WorkloadPrincipal(AGENT, name, project);
        default -> null;
      };
    } catch (CertificateParsingException e) {
      return null;
    }
  }

  // --- helpers ----------------------------------------------------------------------------------

  private static boolean fit(String name) {
    return name != null && NAME.matcher(name).matches();
  }

  private static Map<String, Object> claims(JsonWebToken token) {
    Map<String, Object> claims = new LinkedHashMap<>();
    if (token == null || token.getClaimNames() == null) {
      return claims;
    }
    for (String name : token.getClaimNames()) {
      Object value = token.getClaim(name);
      if (value != null) {
        claims.put(name, value);
      }
    }
    return claims;
  }

  private static List<String> texts(Object value) {
    List<String> texts = new ArrayList<>();
    if (value instanceof Iterable<?> many) {
      for (Object one : many) {
        String text = text(one);
        if (text != null) {
          texts.add(text);
        }
      }
    } else {
      String text = text(value);
      if (text != null) {
        texts.add(text);
      }
    }
    return texts;
  }

  private static String text(Object value) {
    if (value == null) {
      return null;
    }
    String text = value instanceof JsonString json ? json.getString() : value.toString();
    return text.isBlank() ? null : text;
  }
}
