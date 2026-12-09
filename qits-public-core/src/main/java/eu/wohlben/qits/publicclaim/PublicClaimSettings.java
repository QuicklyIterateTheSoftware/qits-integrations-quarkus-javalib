package eu.wohlben.qits.publicclaim;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.eclipse.microprofile.config.Config;

/**
 * The {@code qits.public.*} keys and the claim file, read once at startup. Read from the {@link
 * Config} and never injected, for {@code TrustSettings}' reason: the address's default comes from
 * {@code QITS_DOMAIN}, and a blank domain must be named, not fail an injection.
 *
 * @param prefixes what to claim; empty means the claim is off and {@code off} says why
 * @param off why nothing is claimed, or null
 * @param refusal why the service must not start, or null
 */
public record PublicClaimSettings(
    List<String> prefixes,
    String off,
    String refusal,
    String host,
    int port,
    String serverName,
    String file,
    String service,
    String version,
    String targetHost,
    Optional<Integer> targetPort,
    Duration releaseGrace,
    Duration drainTimeout,
    Guard guard) {

  public static final String PREFIX = "qits.public.";
  public static final String ENABLED = PREFIX + "enabled";
  public static final String ADDRESS = PREFIX + "address";
  public static final String SERVER_NAME = PREFIX + "server-name";
  public static final String VARIANT = PREFIX + "variant";
  public static final String TARGET_HOST = PREFIX + "target-host";
  public static final String TARGET_PORT = PREFIX + "target-port";
  public static final String RELEASE_GRACE = PREFIX + "release-grace";
  public static final String DRAIN_TIMEOUT = PREFIX + "drain-timeout";
  public static final String PUBLIC_HOST = PREFIX + "public-host";

  /**
   * qits-public's label; its host is {@code public.qits.<domain>}. qits-ingress-core's {@code
   * PlatformHosts.PUBLIC_LABEL}, which refuses that host as a platform page; this module does not
   * depend on that one, so {@code PublicLabelTest} reads it from its source.
   */
  static final String PUBLIC_LABEL = "public";
  public static final String EXTRA_HEADERS = PREFIX + "extra-headers";
  public static final String MAX_HEADER_BYTES = PREFIX + "max-header-bytes";
  public static final String MAX_BODY_BYTES = PREFIX + "max-body-bytes";
  public static final String HEADER_TIMEOUT = PREFIX + "header-timeout";
  public static final String BODY_TIMEOUT = PREFIX + "body-timeout";
  public static final String IDLE_TIMEOUT = PREFIX + "idle-timeout";
  public static final String MAX_STREAMS = PREFIX + "max-streams";
  public static final String MAX_REQUEST_DURATION = PREFIX + "max-request-duration";

  /** Where the claim file sits on the classpath: the service's pom copies .config/qits there. */
  public static final String RESOURCE_DIR = "qits/";

  /**
   * @param resource reads a classpath resource's text, or empty when there is none
   */
  public static PublicClaimSettings from(Config config, Function<String, Optional<String>> resource) {
    String variant =
        get(config, VARIANT).or(() -> get(config, "QITS_VARIANT")).orElse("");
    String file = RESOURCE_DIR + ClaimFile.name(variant);
    String service =
        get(config, "QITS_APPLICATION").or(() -> get(config, "quarkus.application.name")).orElse("");
    String version = get(config, "quarkus.application.version").orElse("");
    String targetHost = get(config, TARGET_HOST).orElse("127.0.0.1");
    Optional<Integer> targetPort = config.getOptionalValue(TARGET_PORT, Integer.class);
    Duration grace;
    Duration drain;
    try {
      grace = duration(config, RELEASE_GRACE, Duration.ofSeconds(1));
      drain = duration(config, DRAIN_TIMEOUT, Duration.ofSeconds(20));
    } catch (IllegalArgumentException e) {
      return refuse(e.getMessage(), file);
    }
    String serverName = get(config, SERVER_NAME).orElse(null);
    if (!PublicSockets.reachable(targetHost)) {
      return refuse(TARGET_HOST + " '" + targetHost + "' is not an IPv4 loopback address", file);
    }

    if (!config.getOptionalValue(ENABLED, Boolean.class).orElse(true)) {
      return off(ENABLED + " is false", file, service, version, targetHost, targetPort, grace, drain);
    }
    Optional<String> text = resource.apply(file);
    if (text.isEmpty()) {
      return off("the service ships no " + file, file, service, version, targetHost, targetPort, grace, drain);
    }
    List<String> prefixes;
    try {
      prefixes = ClaimFile.parse(text.get(), file);
    } catch (IllegalArgumentException e) {
      return refuse(e.getMessage(), file);
    }
    if (prefixes.isEmpty()) {
      return off(file + " claims nothing", file, service, version, targetHost, targetPort, grace, drain);
    }
    String address =
        get(config, ADDRESS)
            .or(() -> get(config, "QITS_DOMAIN").map(d -> PUBLIC_LABEL + ".qits." + d + ":443"))
            .orElse("");
    if (address.isBlank()) {
      return refuse(file + " claims paths, but neither " + ADDRESS + " nor QITS_DOMAIN is set", file);
    }
    int colon = address.lastIndexOf(':');
    String host = colon > 0 ? address.substring(0, colon) : address;
    int port;
    try {
      port = colon > 0 ? Integer.parseInt(address.substring(colon + 1)) : 443;
    } catch (NumberFormatException e) {
      return refuse(ADDRESS + " '" + address + "' is not host:port", file);
    }
    if (host.isBlank() || host.startsWith(".") || host.contains("..") || port <= 0 || port > 65535) {
      return refuse(ADDRESS + " '" + address + "' names no usable host", file);
    }
    Guard guard;
    try {
      guard =
          new Guard(
              get(config, PUBLIC_HOST).orElse(serverName != null ? serverName : host),
              get(config, EXTRA_HEADERS)
                  .map(v -> java.util.Arrays.stream(v.split(",")).map(String::strip).filter(x -> !x.isEmpty()).toList())
                  .orElse(List.of()),
              (int) count(config, MAX_HEADER_BYTES, Guard.DEFAULT_MAX_HEADER_BYTES),
              count(config, MAX_BODY_BYTES, Guard.DEFAULT_MAX_BODY_BYTES),
              duration(config, HEADER_TIMEOUT, Guard.DEFAULT_HEADER_TIMEOUT),
              duration(config, BODY_TIMEOUT, Guard.DEFAULT_BODY_TIMEOUT),
              duration(config, IDLE_TIMEOUT, Guard.DEFAULT_IDLE_TIMEOUT),
              (int) count(config, MAX_STREAMS, Guard.DEFAULT_MAX_STREAMS),
              duration(config, MAX_REQUEST_DURATION, Guard.DEFAULT_MAX_REQUEST_DURATION));
    } catch (IllegalArgumentException e) {
      return refuse(e.getMessage(), file);
    }
    return new PublicClaimSettings(
        prefixes, null, null, host, port, serverName, file, service, version, targetHost, targetPort,
        grace, drain, guard);
  }

  private static PublicClaimSettings off(
      String why, String file, String service, String version, String targetHost,
      Optional<Integer> targetPort, Duration grace, Duration drain) {
    return new PublicClaimSettings(
        List.of(), why, null, null, 0, null, file, service, version, targetHost, targetPort, grace, drain,
        null);
  }

  private static PublicClaimSettings refuse(String why, String file) {
    return new PublicClaimSettings(
        List.of(), null, why, null, 0, null, file, null, null, null, Optional.empty(), null, null,
        null);
  }

  /**
   * A duration as Quarkus spells one ({@code 500ms}, {@code 5s}, {@code 2m}, a bare number of
   * seconds, or ISO {@code PT5S}). Parsed here, not by a converter: plain SmallRye reads only the
   * ISO form, so a Quarkus converter would be one more thing the two builds must agree on.
   */
  static Duration duration(Config config, String key, Duration def) {
    Optional<String> raw = get(config, key);
    if (raw.isEmpty()) {
      return def;
    }
    String v = raw.get().toLowerCase(java.util.Locale.ROOT);
    try {
      Duration d;
      if (v.startsWith("pt") || v.startsWith("p")) {
        d = Duration.parse(v.toUpperCase(java.util.Locale.ROOT));
      } else if (v.endsWith("ms")) {
        d = Duration.ofMillis(Long.parseLong(v.substring(0, v.length() - 2)));
      } else if (v.endsWith("s")) {
        d = Duration.ofSeconds(Long.parseLong(v.substring(0, v.length() - 1)));
      } else if (v.endsWith("m")) {
        d = Duration.ofMinutes(Long.parseLong(v.substring(0, v.length() - 1)));
      } else if (v.endsWith("h")) {
        d = Duration.ofHours(Long.parseLong(v.substring(0, v.length() - 1)));
      } else {
        d = Duration.ofSeconds(Long.parseLong(v));
      }
      if (d.isNegative() || d.isZero()) {
        throw new IllegalArgumentException("not positive");
      }
      return d;
    } catch (RuntimeException e) {
      throw new IllegalArgumentException(key + " '" + raw.get() + "' is not a positive duration such as 5s");
    }
  }

  /** A positive whole number; a bound that is not one refuses the start. */
  static long count(Config config, String key, long def) {
    Optional<String> raw = get(config, key);
    if (raw.isEmpty()) {
      return def;
    }
    long v;
    try {
      v = Long.parseLong(raw.get());
    } catch (NumberFormatException e) {
      v = -1;
    }
    if (v <= 0 || v > Integer.MAX_VALUE && !key.equals(MAX_BODY_BYTES)) {
      throw new IllegalArgumentException(key + " '" + raw.get() + "' is not a positive whole number");
    }
    return v;
  }

  private static Optional<String> get(Config config, String key) {
    try {
      return config.getOptionalValue(key, String.class).map(String::strip).filter(v -> !v.isEmpty());
    } catch (RuntimeException e) {
      return Optional.empty(); // an expression over a blank variable
    }
  }
}
