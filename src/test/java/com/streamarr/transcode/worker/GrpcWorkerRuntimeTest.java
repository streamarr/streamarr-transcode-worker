package com.streamarr.transcode.worker;

import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.workerConfigurationBuilder;
import static com.streamarr.transcode.worker.support.TestDomainResolverProvider.IPV4_FIRST_NAME;
import static com.streamarr.transcode.worker.support.TestDomainResolverProvider.IPV6_FIRST_NAME;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetSocketAddress;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("gRPC Worker Runtime Tests")
class GrpcWorkerRuntimeTest {

  private static final int SERVER_PORT = 9090;

  private final GrpcWorkerRuntime runtime = new GrpcWorkerRuntime();

  @Test
  @DisplayName("Should look up the address that an IP literal names when the host is an IP literal")
  void shouldLookUpTheAddressThatAnIpLiteralNamesWhenTheHostIsAnIpLiteral() throws Exception {
    var addresses = runtime.lookUp("127.0.0.1", SERVER_PORT);

    assertThat(addresses).containsExactly(new InetSocketAddress("127.0.0.1", SERVER_PORT));
  }

  @Test
  @DisplayName("Should look up every IPv4 address in order when a name lists an IPv4 address first")
  void shouldLookUpEveryIpv4AddressInOrderWhenANameListsAnIpv4AddressFirst() throws Exception {
    var addresses = runtime.lookUp(IPV4_FIRST_NAME, SERVER_PORT);

    assertThat(addresses)
        .containsExactly(
            new InetSocketAddress("192.0.2.4", SERVER_PORT),
            new InetSocketAddress("192.0.2.5", SERVER_PORT));
  }

  @Test
  @DisplayName("Should look up only the IPv6 addresses when a name lists an IPv6 address first")
  void shouldLookUpOnlyTheIpv6AddressesWhenANameListsAnIpv6AddressFirst() throws Exception {
    var addresses = runtime.lookUp(IPV6_FIRST_NAME, SERVER_PORT);

    assertThat(addresses)
        .containsExactly(
            new InetSocketAddress("2001:db8::6", SERVER_PORT),
            new InetSocketAddress("2001:db8::7", SERVER_PORT));
  }

  @Test
  @DisplayName(
      "Should name the server's host name as the authority when it connects to a looked-up"
          + " address")
  void shouldNameTheServersHostNameAsTheAuthorityWhenItConnectsToALookedUpAddress()
      throws Exception {
    var address = runtime.lookUp("localhost", SERVER_PORT).getFirst();

    var channel =
        runtime.openChannel(
            workerConfigurationBuilder().availableSlots(1).sourceNamespaces(Map.of()).build(),
            address);
    try {
      assertThat(channel.authority()).isEqualTo("localhost:" + SERVER_PORT);
    } finally {
      channel.shutdownNow();
    }
  }
}
