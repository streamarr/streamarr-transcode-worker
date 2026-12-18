package com.streamarr.transcode.worker;

import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.workerConfigurationBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Arrays;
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

    assertThat(addresses)
        .containsExactly(new InetSocketAddress(InetAddress.getLoopbackAddress(), SERVER_PORT));
  }

  @Test
  @DisplayName(
      "Should keep only the addresses of the family listed first when a name resolves to both"
          + " families")
  void shouldKeepOnlyTheAddressesOfTheFamilyListedFirstWhenANameResolvesToBothFamilies()
      throws Exception {
    var resolved = InetAddress.getAllByName("localhost");
    assumeTrue(
        Arrays.stream(resolved).map(Object::getClass).distinct().count() == 2,
        "localhost resolves to IPv4 and IPv6 addresses on this host");

    var addresses = runtime.lookUp("localhost", SERVER_PORT);

    assertThat(addresses)
        .isNotEmpty()
        .allSatisfy(address -> {
          assertThat(address.getAddress()).isInstanceOf(resolved[0].getClass());
          assertThat(address.getPort()).isEqualTo(SERVER_PORT);
        });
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
