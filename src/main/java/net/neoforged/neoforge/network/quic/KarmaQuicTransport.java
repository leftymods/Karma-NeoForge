package net.neoforged.neoforge.network.quic;

import com.mojang.logging.LogUtils;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFactory;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.FixedRecvByteBufAllocator;
import io.netty.channel.MultithreadEventLoopGroup;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.epoll.EpollChannelOption;
import io.netty.channel.epoll.EpollDatagramChannel;
import io.netty.channel.epoll.EpollEventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.InternetProtocolFamily;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.handler.ssl.util.SelfSignedCertificate;
import io.netty.incubator.codec.quic.FlushStrategy;
import io.netty.incubator.codec.quic.InsecureQuicTokenHandler;
import io.netty.incubator.codec.quic.Quic;
import io.netty.incubator.codec.quic.QuicChannel;
import io.netty.incubator.codec.quic.QuicClientCodecBuilder;
import io.netty.incubator.codec.quic.QuicCongestionControlAlgorithm;
import io.netty.incubator.codec.quic.QuicServerCodecBuilder;
import io.netty.incubator.codec.quic.QuicSslContext;
import io.netty.incubator.codec.quic.QuicSslContextBuilder;
import io.netty.incubator.codec.quic.QuicStreamChannel;
import io.netty.incubator.codec.quic.QuicStreamType;
import java.io.File;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.channels.ClosedChannelException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.slf4j.Logger;

/**
 * Pure QUIC/UDP (RFC 9000 + TLS 1.3 + BBR + 0-RTT) transport stack for KarmaNeoForge.
 * Vanilla TCP sockets and TCP fallback are completely removed.
 * Supports explicit IPv4 & IPv6 dual-stack, dedicated multi-thread pools, and Linux SO_REUSEPORT.
 */
public final class KarmaQuicTransport {
    private static final Logger LOGGER = LogUtils.getLogger();

    public static final String ALPN_PROTOCOL = "karma-mc/1";
    private static final int READ_TIMEOUT_SEC = Integer.parseInt(System.getProperty("neoforge.readTimeout", "120"));
    private static final long IDLE_TIMEOUT_MS = Math.max(10_000L, READ_TIMEOUT_SEC * 1000L);
    private static final int QUIC_CONNECT_TIMEOUT_MS = Integer.getInteger("karma.quic.connectTimeoutMs", 10_000);
    private static final long INITIAL_MAX_DATA = 16L * 1024L * 1024L;          // 16 MiB connection window
    private static final long INITIAL_MAX_STREAM_DATA = 4L * 1024L * 1024L;    // 4 MiB per-stream window
    private static final long INITIAL_MAX_STREAMS = 100L;
    private static final long INITIAL_CWND_PACKETS = Long.parseLong(System.getProperty("karma.quic.initialCwnd", "32"));
    private static final long MAX_ACK_DELAY_MS = Long.parseLong(System.getProperty("karma.quic.maxAckDelayMs", "10"));
    private static final int ACK_DELAY_EXPONENT = 3;
    private static final int LOCAL_CID_LENGTH = 8;
    private static final int FLUSH_BYTES = Integer.getInteger("karma.quic.flushBytes", 0);
    private static final int FLUSH_PACKETS = Integer.getInteger("karma.quic.flushPackets", 1);
    private static final int UDP_BUFFER_BYTES = 4 * 1024 * 1024;
    private static final int MAX_RECV_UDP_PAYLOAD = 1472;
    private static final int MAX_SEND_UDP_PAYLOAD = 1350;
    private static final boolean DISCOVER_PMTU = Boolean.parseBoolean(System.getProperty("karma.quic.pmtu", "true"));
    private static final boolean USE_CUBIC = "cubic".equalsIgnoreCase(System.getProperty("karma.quic.cc", "bbr"));
    public static final boolean DOUBLE_ENCRYPT = Boolean.parseBoolean(System.getProperty("karma.quic.doubleEncrypt", "false"));
    private static final WriteBufferWaterMark WATER_MARK = new WriteBufferWaterMark(512 * 1024, 2 * 1024 * 1024);
    private static final FixedRecvByteBufAllocator RCV_ALLOCATOR = new FixedRecvByteBufAllocator(2048);

    private static volatile QuicSslContext CLIENT_SSL_CONTEXT;
    private static volatile QuicSslContext SERVER_SSL_CONTEXT;
    private static volatile EventLoopGroup QUIC_CLIENT_GROUP;
    private static volatile EventLoopGroup QUIC_SERVER_GROUP;
    private static final int QUIC_THREADS = Integer.getInteger(
        "karma.quic.threads",
        Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors()))
    );

    private KarmaQuicTransport() {}

    public static void ensureAvailable() {
        Quic.ensureAvailability();
    }

    private static EventLoopGroup quicGroup(boolean server, EventLoopGroup fallback) {
        if (fallback instanceof EpollEventLoopGroup) {
            return fallback;
        }
        EventLoopGroup existing = server ? QUIC_SERVER_GROUP : QUIC_CLIENT_GROUP;
        if (existing != null) {
            return existing;
        }
        synchronized (KarmaQuicTransport.class) {
            existing = server ? QUIC_SERVER_GROUP : QUIC_CLIENT_GROUP;
            if (existing == null) {
                String prefix = server ? "Karma-QUIC-Server-" : "Karma-QUIC-Client-";
                AtomicInteger idx = new AtomicInteger(1);
                existing = new NioEventLoopGroup(QUIC_THREADS, r -> {
                    Thread t = new Thread(r, prefix + idx.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                });
                if (server) {
                    QUIC_SERVER_GROUP = existing;
                } else {
                    QUIC_CLIENT_GROUP = existing;
                }
                LOGGER.info("Initialized {} dedicated multi-thread QUIC pool ({} threads)", prefix, QUIC_THREADS);
            }
            return existing;
        }
    }

    private static QuicCongestionControlAlgorithm congestionAlgorithm() {
        return USE_CUBIC ? QuicCongestionControlAlgorithm.CUBIC : QuicCongestionControlAlgorithm.BBR;
    }

    private static FlushStrategy flushStrategy() {
        if (FLUSH_BYTES > 0) {
            return FlushStrategy.afterNumBytes(FLUSH_BYTES);
        }
        return FlushStrategy.afterNumPackets(Math.max(1, FLUSH_PACKETS));
    }

    private static ChannelFactory<? extends DatagramChannel> datagramFactory(
        EventLoopGroup group,
        InternetProtocolFamily family
    ) {
        if (group instanceof EpollEventLoopGroup) {
            return () -> new EpollDatagramChannel(family);
        }
        return () -> new NioDatagramChannel(family);
    }

    private static InternetProtocolFamily familyOf(InetAddress addr) {
        return addr instanceof Inet4Address ? InternetProtocolFamily.IPv4 : InternetProtocolFamily.IPv6;
    }

    private static InetSocketAddress wildcardBind(InternetProtocolFamily family, int port) {
        return family == InternetProtocolFamily.IPv4
            ? new InetSocketAddress("0.0.0.0", port)
            : new InetSocketAddress("::", port);
    }

    private static QuicSslContext getClientSslContext() {
        QuicSslContext ctx = CLIENT_SSL_CONTEXT;
        if (ctx != null) {
            return ctx;
        }
        synchronized (KarmaQuicTransport.class) {
            if (CLIENT_SSL_CONTEXT == null) {
                CLIENT_SSL_CONTEXT = QuicSslContextBuilder.forClient()
                    .trustManager(InsecureTrustManagerFactory.INSTANCE)
                    .applicationProtocols(ALPN_PROTOCOL)
                    .earlyData(true)
                    .build();
            }
            return CLIENT_SSL_CONTEXT;
        }
    }

    private static QuicSslContext getServerSslContext() {
        QuicSslContext ctx = SERVER_SSL_CONTEXT;
        if (ctx != null) {
            return ctx;
        }
        synchronized (KarmaQuicTransport.class) {
            if (SERVER_SSL_CONTEXT == null) {
                SelfSignedCertificate ssc = null;
                try {
                    String certPath = System.getProperty("karma.quic.cert");
                    String keyPath = System.getProperty("karma.quic.key");
                    if (certPath != null && keyPath != null && !certPath.isBlank() && !keyPath.isBlank()) {
                        SERVER_SSL_CONTEXT = QuicSslContextBuilder.forServer(new File(keyPath), null, new File(certPath))
                            .applicationProtocols(ALPN_PROTOCOL)
                            .earlyData(true)
                            .build();
                        LOGGER.info("KarmaNeoForge QUIC server using TLS cert: {}", certPath);
                    } else {
                        ssc = new SelfSignedCertificate("karma-neoforge.local");
                        SERVER_SSL_CONTEXT = QuicSslContextBuilder.forServer(ssc.key(), null, ssc.cert())
                            .applicationProtocols(ALPN_PROTOCOL)
                            .earlyData(true)
                            .build();
                        LOGGER.info("KarmaNeoForge QUIC server generated self-signed TLS 1.3 certificate");
                    }
                } catch (Exception e) {
                    throw new IllegalStateException("Failed to initialize KarmaNeoForge QUIC server TLS context", e);
                } finally {
                    if (ssc != null) {
                        ssc.delete();
                    }
                }
            }
            return SERVER_SSL_CONTEXT;
        }
    }

    /**
     * Connects to the target server purely over QUIC/UDP with explicit IPv4/IPv6 socket matching.
     * Link-local IPv6 addresses without scope id map cleanly to IPv4 loopback (127.0.0.1).
     */
    public static ChannelFuture connect(
        InetSocketAddress target,
        EventLoopGroup workerGroup,
        Consumer<ChannelPipeline> streamPipelineInitializer
    ) {
        ensureAvailable();
        InetAddress rawAddr = target.getAddress();
        if (rawAddr == null) {
            throw new IllegalArgumentException("Unresolved QUIC target address: " + target);
        }
        InternetProtocolFamily family = familyOf(rawAddr);
        final InetSocketAddress connectTarget;
        if (rawAddr instanceof Inet6Address inet6 && inet6.isLinkLocalAddress() && inet6.getScopeId() == 0) {
            try {
                connectTarget = new InetSocketAddress(InetAddress.getByAddress("127.0.0.1", new byte[]{127, 0, 0, 1}), target.getPort());
            } catch (UnknownHostException impossible) {
                throw new IllegalStateException(impossible);
            }
            family = InternetProtocolFamily.IPv4;
            LOGGER.warn("Target {} is a link-local IPv6 address without scope id; using IPv4 loopback {}", target, connectTarget);
        } else {
            connectTarget = target;
        }

        final EventLoopGroup quicWorker = quicGroup(false, workerGroup);
        final QuicCongestionControlAlgorithm cc = congestionAlgorithm();
        LOGGER.info("Connecting via pure KarmaNeoForge QUIC/UDP ({}, {}, TLS 1.3, 0-RTT, cwnd={}, ALPN={}) to {}",
            family, cc, INITIAL_CWND_PACKETS, ALPN_PROTOCOL, connectTarget);

        QuicClientCodecBuilder codecBuilder = new QuicClientCodecBuilder()
            .sslContext(getClientSslContext())
            .congestionControlAlgorithm(cc)
            .initialCongestionWindowPackets((int) INITIAL_CWND_PACKETS)
            .maxAckDelay(MAX_ACK_DELAY_MS, TimeUnit.MILLISECONDS)
            .ackDelayExponent(ACK_DELAY_EXPONENT)
            .localConnectionIdLength(LOCAL_CID_LENGTH)
            .maxIdleTimeout(IDLE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .initialMaxData(INITIAL_MAX_DATA)
            .initialMaxStreamDataBidirectionalLocal(INITIAL_MAX_STREAM_DATA)
            .initialMaxStreamDataBidirectionalRemote(INITIAL_MAX_STREAM_DATA)
            .initialMaxStreamsBidirectional(INITIAL_MAX_STREAMS)
            .initialMaxStreamsUnidirectional(INITIAL_MAX_STREAMS)
            .maxRecvUdpPayloadSize(MAX_RECV_UDP_PAYLOAD)
            .maxSendUdpPayloadSize(MAX_SEND_UDP_PAYLOAD)
            .discoverPmtu(DISCOVER_PMTU)
            .grease(false)
            .flushStrategy(flushStrategy())
            .activeMigration(true);
        if (USE_CUBIC) {
            codecBuilder.hystart(true);
        }
        ChannelHandler codec = codecBuilder.build();

        ChannelFuture bindFuture = new Bootstrap()
            .group(quicWorker)
            .channelFactory(datagramFactory(quicWorker, family))
            .option(ChannelOption.SO_RCVBUF, UDP_BUFFER_BYTES)
            .option(ChannelOption.SO_SNDBUF, UDP_BUFFER_BYTES)
            .option(ChannelOption.RCVBUF_ALLOCATOR, RCV_ALLOCATOR)
            .handler(codec)
            .bind(wildcardBind(family, 0));

        Channel udpChannel = bindFuture.channel();
        ChannelPromise connectPromise = udpChannel.newPromise();
        AtomicBoolean decided = new AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicReference<QuicChannel> activeQuic = new java.util.concurrent.atomic.AtomicReference<>();

        connectPromise.addListener(f -> {
            if (f.isCancelled()) {
                decided.set(true);
                QuicChannel qc = activeQuic.getAndSet(null);
                if (qc != null) {
                    qc.close().addListener(qcf -> udpChannel.close());
                } else {
                    udpChannel.close();
                }
            }
        });

        bindFuture.addListener((ChannelFuture bf) -> {
            if (decided.get() || connectPromise.isCancelled() || connectPromise.isDone()) {
                udpChannel.close();
                return;
            }
            if (!bf.isSuccess()) {
                decided.set(true);
                connectPromise.tryFailure(bf.cause());
                return;
            }
            QuicChannel.newBootstrap(udpChannel)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, Math.max(1000, QUIC_CONNECT_TIMEOUT_MS))
                .streamHandler(new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelActive(ChannelHandlerContext ctx) {
                        ctx.fireChannelActive();
                    }
                })
                .remoteAddress(connectTarget)
                .connect()
                .addListener(qf -> {
                    if (decided.get() || connectPromise.isCancelled() || connectPromise.isDone()) {
                        if (qf.isSuccess()) {
                            QuicChannel qc = (QuicChannel) qf.getNow();
                            qc.close().addListener(qcf -> udpChannel.close());
                        } else {
                            udpChannel.close();
                        }
                        return;
                    }
                    if (!qf.isSuccess()) {
                        decided.set(true);
                        udpChannel.close();
                        connectPromise.tryFailure(qf.cause());
                        return;
                    }
                    QuicChannel quicChannel = (QuicChannel) qf.getNow();
                    activeQuic.set(quicChannel);
                    quicChannel.createStream(QuicStreamType.BIDIRECTIONAL, new ChannelInitializer<QuicStreamChannel>() {
                        @Override
                        protected void initChannel(QuicStreamChannel ch) {
                            if (decided.get()) {
                                ch.close();
                                return;
                            }
                            ch.config().setWriteBufferWaterMark(WATER_MARK);
                            streamPipelineInitializer.accept(ch.pipeline());
                            ch.pipeline().addLast("karma_quic_ready", new ChannelInboundHandlerAdapter() {
                                @Override
                                public void channelActive(ChannelHandlerContext ctx) {
                                    ctx.pipeline().remove(this);
                                    if (!decided.compareAndSet(false, true)) {
                                        ctx.close();
                                        quicChannel.close().addListener(qcf -> udpChannel.close());
                                        return;
                                    }
                                    // Fire channelActive downstream first so Connection.channel/address are set before sync() returns.
                                    ctx.fireChannelActive();
                                    connectPromise.trySuccess();
                                }
                            });
                        }
                    }).addListener(sf -> {
                        if (!sf.isSuccess()) {
                            decided.set(true);
                            quicChannel.close().addListener(qcf -> udpChannel.close());
                            connectPromise.tryFailure(sf.cause());
                            return;
                        }
                        QuicStreamChannel stream = (QuicStreamChannel) sf.getNow();
                        if (connectPromise.isCancelled()) {
                            stream.close();
                            quicChannel.close().addListener(qcf -> udpChannel.close());
                            return;
                        }
                        stream.closeFuture().addListener(cf -> {
                            if (decided.compareAndSet(false, true)) {
                                connectPromise.tryFailure(new ClosedChannelException());
                            }
                            quicChannel.close().addListener(qcf -> udpChannel.close());
                        });
                    });
                });
        });

        return connectPromise;
    }

    /**
     * Starts a pure QUIC/UDP server listener on the given address/port.
     * On Linux with Epoll, binds one socket per EventLoop thread with SO_REUSEPORT so the kernel
     * distributes incoming UDP datagrams across all CPU cores.
     */
    public static List<ChannelFuture> startServer(
        InetAddress bindAddress,
        int port,
        EventLoopGroup workerGroup,
        Consumer<ChannelPipeline> streamPipelineInitializer
    ) {
        ensureAvailable();
        InternetProtocolFamily family = familyOf(bindAddress);
        final EventLoopGroup quicServerWorker = quicGroup(true, workerGroup);
        final boolean isEpoll = quicServerWorker instanceof EpollEventLoopGroup;
        final int socketCount = isEpoll && quicServerWorker instanceof MultithreadEventLoopGroup mt
            ? Math.max(1, mt.executorCount())
            : 1;
        QuicCongestionControlAlgorithm cc = congestionAlgorithm();
        LOGGER.info("Starting pure KarmaNeoForge QUIC/UDP server ({}, {}, sockets={}, TLS 1.3, 0-RTT, cwnd={}, ALPN={}) on {}:{}",
            family, cc, socketCount, INITIAL_CWND_PACKETS, ALPN_PROTOCOL, bindAddress, port);

        List<ChannelFuture> bound = new ArrayList<>(socketCount);
        try {
            for (int s = 0; s < socketCount; s++) {
                QuicServerCodecBuilder codecBuilder = new QuicServerCodecBuilder()
                    .sslContext(getServerSslContext())
                    .congestionControlAlgorithm(cc)
                    .initialCongestionWindowPackets((int) INITIAL_CWND_PACKETS)
                    .maxAckDelay(MAX_ACK_DELAY_MS, TimeUnit.MILLISECONDS)
                    .ackDelayExponent(ACK_DELAY_EXPONENT)
                    .localConnectionIdLength(LOCAL_CID_LENGTH)
                    .maxIdleTimeout(IDLE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    .initialMaxData(INITIAL_MAX_DATA)
                    .initialMaxStreamDataBidirectionalLocal(INITIAL_MAX_STREAM_DATA)
                    .initialMaxStreamDataBidirectionalRemote(INITIAL_MAX_STREAM_DATA)
                    .initialMaxStreamsBidirectional(INITIAL_MAX_STREAMS)
                    .initialMaxStreamsUnidirectional(INITIAL_MAX_STREAMS)
                    .maxRecvUdpPayloadSize(MAX_RECV_UDP_PAYLOAD)
                    .maxSendUdpPayloadSize(MAX_SEND_UDP_PAYLOAD)
                    .discoverPmtu(DISCOVER_PMTU)
                    .grease(false)
                    .flushStrategy(flushStrategy())
                    // Multi-socket SO_REUSEPORT routes by 4-tuple, so only enable active migration on single-socket binds.
                    .activeMigration(socketCount == 1)
                    .tokenHandler(InsecureQuicTokenHandler.INSTANCE)
                    .handler(new ChannelInboundHandlerAdapter())
                    .streamHandler(new ChannelInitializer<QuicStreamChannel>() {
                        @Override
                        protected void initChannel(QuicStreamChannel ch) {
                            ch.config().setWriteBufferWaterMark(WATER_MARK);
                            streamPipelineInitializer.accept(ch.pipeline());
                        }
                    });
                if (USE_CUBIC) {
                    codecBuilder.hystart(true);
                }
                ChannelHandler codec = codecBuilder.build();

                Bootstrap serverBootstrap = new Bootstrap()
                    .group(quicServerWorker)
                    .channelFactory(datagramFactory(quicServerWorker, family))
                    .option(ChannelOption.SO_REUSEADDR, true)
                    .option(ChannelOption.SO_RCVBUF, UDP_BUFFER_BYTES)
                    .option(ChannelOption.SO_SNDBUF, UDP_BUFFER_BYTES)
                    .option(ChannelOption.RCVBUF_ALLOCATOR, RCV_ALLOCATOR)
                    .handler(codec);
                if (isEpoll) {
                    serverBootstrap.option(EpollChannelOption.SO_REUSEPORT, true);
                }
                bound.add(serverBootstrap.bind(bindAddress, port).syncUninterruptibly());
            }
        } catch (Throwable t) {
            for (ChannelFuture f : bound) {
                f.channel().close();
            }
            throw t;
        }
        return bound;
    }
}
