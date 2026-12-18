package com.streamarr.transcode.worker.support;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.net.spi.InetAddressResolver;
import java.net.spi.InetAddressResolverProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * The JVM's resolver in every test: it answers each name below, under the reserved {@code .test}
 * domain, with fixed addresses in the order listed, as a system that keeps the order of the DNS
 * answer does, and passes every other name to the JVM's own resolver.
 */
public final class TestDomainResolverProvider extends InetAddressResolverProvider {

  /** Resolves to 192.0.2.4, 2001:db8::6 and 192.0.2.5, in that order. */
  public static final String IPV4_FIRST_NAME = "ipv4-first.streamarr.test";

  /** Resolves to 2001:db8::6, 192.0.2.4 and 2001:db8::7, in that order. */
  public static final String IPV6_FIRST_NAME = "ipv6-first.streamarr.test";

  private static final Map<String, List<String>> ANSWERS =
      Map.of(
          IPV4_FIRST_NAME, List.of("192.0.2.4", "2001:db8::6", "192.0.2.5"),
          IPV6_FIRST_NAME, List.of("2001:db8::6", "192.0.2.4", "2001:db8::7"));

  @Override
  public InetAddressResolver get(Configuration configuration) {
    return new Resolver(configuration.builtinResolver());
  }

  @Override
  public String name() {
    return "Streamarr test domain resolver";
  }

  private record Resolver(InetAddressResolver builtin) implements InetAddressResolver {

    @Override
    public Stream<InetAddress> lookupByName(String host, LookupPolicy policy)
        throws UnknownHostException {
      if (!ANSWERS.containsKey(host)) {
        return builtin.lookupByName(host, policy);
      }

      var addresses = new ArrayList<InetAddress>();
      for (var literal : ANSWERS.get(host)) {
        addresses.add(InetAddress.getByAddress(host, InetAddress.ofLiteral(literal).getAddress()));
      }

      return addresses.stream();
    }

    @Override
    public String lookupByAddress(byte[] address) throws UnknownHostException {
      return builtin.lookupByAddress(address);
    }
  }
}
