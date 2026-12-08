package snowblossom.client;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.NettyChannelBuilder;
import io.netty.handler.ssl.SslContext;
import java.util.logging.Level;
import java.util.logging.Logger;
import snowblossom.lib.AddressSpecHash;
import snowblossom.lib.NetworkParams;
import snowblossom.lib.SystemUtil;
import snowblossom.lib.tls.SnowTrustManagerFactorySpi;

public class NettyChannelFactory implements StubUtil.ChannelFactory
{
  private static final Logger logger = Logger.getLogger("snowblossom.client");

  @Override
  public ManagedChannel openChannel(
    String host,
    int port,
    String scheme,
    AddressSpecHash expected_key,
    NetworkParams params)
    throws Exception
  {
    if (scheme.equals("grpc"))
    {
      return ManagedChannelBuilder
        .forAddress(host, port)
        .usePlaintext()
        .maxInboundMessageSize(params.getGrpcMaxMessageSize())
        .build();
    }
    else if (scheme.equals("grpc+tls"))
    {
      if (!SystemUtil.isJvm64Bit())
      {
        logger.log(Level.SEVERE, "Unable to use grpc+tls without 64-bit JVM");
        throw new Exception("64 bit JVM required for TLS");
      }

      SslContext ssl_ctx = GrpcSslContexts.forClient()
        .trustManager(SnowTrustManagerFactorySpi.getFactory(expected_key, params))
        .build();
      return NettyChannelBuilder
        .forAddress(host, port)
        .useTransportSecurity()
        .sslContext(ssl_ctx)
        .maxInboundMessageSize(params.getGrpcMaxMessageSize())
        .build();
    }
    else
    {
      throw new Exception("Unknown scheme: " + scheme);
    }
  }
}
