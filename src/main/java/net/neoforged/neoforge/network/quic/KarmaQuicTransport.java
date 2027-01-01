package net.neoforged.neoforge.network.quic;

import com.mojang.logging.LogUtils;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelException;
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
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.epoll.EpollDatagramChannel;
import io.netty.channel.epoll.EpollEventLoopGroup;
import io.netty.channel.epoll.EpollSocketChannel;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.InternetProtocolFamily;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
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
import java.nio.channels.ClosedChannelException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.slf4j.Logger;

/**
 * Bulletproof QUIC (RFC 9000 over UDP + TLS 1.3 + BBR) transport stack for KarmaNeoForge
 * with full IPv4 + IPv6 support and automatic fast TCP failsafe fallback.
 */
public final class KarmaQuicTransport {
    private static final Logger LOGGER = LogUtils.getLogger();

    public static final String ALPN_PROTOCOL = "karma-mc/1";
    private static final int READ_TIMEOUT_SEC = Integer.parseInt(System.getProperty("neoforge.readTimeout", "120"));
    private static final long IDLE_TIMEOUT_MS = Math.max(10_000L, READ_TIMEOUT_SEC * 1000L);
    private static final long QUIC_CONNECT_TIMEOUT_MS = Long.parseLong(System.getProperty("karma.quic.connectTimeoutMs", "2500"));
    private static final boolean TCP_FALLBACK_ENABLED = Boolean.parseBoolean(System.getProperty("karma.quic.tcpFallback", "true"));
    private static final long INITIAL_MAX_DATA = 16L * 1024L * 1024L;          // 16 MiB connection window
    private static final long INITIAL_MAX_STREAM_DATA = 4L * 1024L * 1024L;    // 4 MiB per-stream window
    private static final long INITIAL_MAX_STREAMS = 100L;
    private static final long INITIAL_CWND_PACKETS = Long.parseLong(System.getProperty("karma.quic.initialCwnd", "32"));
    private static final long MAX_ACK_DELAY_MS = Long.parseLong(System.getProperty("karma.quic.maxAckDelayMs", "10"));
    private static final int ACK_DELAY_EXPONENT = 3;
    private static final int LOCAL_CID_LENGTH = 8;
    private static final int FLUSH_BYTES = Integer.parseInt(System.getProperty("karma.quic.flushBytes", "16384"));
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
                java.util.concurrent.atomic.AtomicInteger idx = new java.util.concurrent.atomic.AtomicInteger(1);
                existing = new io.netty.channel.nio.NioEventLoopGroup(QUIC_THREADS, r -> {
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

    private KarmaQuicTransport() {}

    public static void ensureAvailable() {
        Quic.ensureAvailability();
    }

    private static QuicCongestionControlAlgorithm congestionAlgorithm() {
        return USE_CUBIC ? QuicCongestionControlAlgorithm.CUBIC : QuicCongestionControlAlgorithm.BBR;
    }

    private static io.netty.channel.ChannelFactory<? extends DatagramChannel> datagramFactory(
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
     * Connects to the target server using QUIC/UDP with explicit IPv4/IPv6 socket matching.
     * On QUIC failure or timeout (e.g. TCP-only server or blocked UDP), transparently falls
     * back to a tuned TCP connection so connections are rock-solid.
     */
    public static ChannelFuture connect(
        InetSocketAddress target,
        EventLoopGroup workerGroup,
        Consumer<ChannelPipeline> streamPipelineInitializer
    ) {
        InetAddress rawAddr = target.getAddress();
        InternetProtocolFamily family = familyOf(rawAddr);
        // Strip unroutable Windows link-local scope issues on localhost/same-host IPv6 by preferring IPv4 loopback when appropriate.
        final InetSocketAddress connectTarget;
        if (rawAddr instanceof Inet6Address inet6 && inet6.isLinkLocalAddress() && inet6.getScopeId() == 0) {
            try {
                connectTarget = new InetSocketAddress(InetAddress.getByAddress("127.0.0.1", new byte[]{127, 0, 0, 1}), target.getPort());
            } catch (java.net.UnknownHostException impossible) {
                throw new IllegalStateException(impossible);
            }
            family = InternetProtocolFamily.IPv4;
            LOGGER.warn("Target {} is a link-local IPv6 address without scope id; using IPv4 loopback {}", target, connectTarget);
        } else {
            connectTarget = target;
        }

        final InternetProtocolFamily finalFamily = family;
        final EventLoopGroup quicWorker = quicGroup(false, workerGroup);
        final ChannelFuture initBind;
        final QuicCongestionControlAlgorithm cc = congestionAlgorithm();
        try {
            ensureAvailable();
            LOGGER.info("Connecting via KarmaNeoForge QUIC/UDP ({}, {}, TLS 1.3, 0-RTT, cwnd={}, ALPN={}) to {}",
                finalFamily, cc, INITIAL_CWND_PACKETS, ALPN_PROTOCOL, connectTarget);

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
                .flushStrategy(FlushStrategy.afterNumBytes(FLUSH_BYTES))
                .activeMigration(true);
            if (USE_CUBIC) {
                codecBuilder.hystart(true);
            }
            ChannelHandler codec = codecBuilder.build();

            initBind = new Bootstrap()
                .group(quicWorker)
                .channelFactory(datagramFactory(quicWorker, finalFamily))
                .option(ChannelOption.SO_RCVBUF, UDP_BUFFER_BYTES)
                .option(ChannelOption.SO_SNDBUF, UDP_BUFFER_BYTES)
                .option(ChannelOption.RCVBUF_ALLOCATOR, RCV_ALLOCATOR)
                .handler(codec)
                .bind(wildcardBind(finalFamily, 0));
        } catch (Throwable t) {
            if (TCP_FALLBACK_ENABLED) {
                LOGGER.warn("QUIC unavailable ({}); falling back to tuned TCP for {}", t.toString(), connectTarget);
                return connectTcpFallback(connectTarget, workerGroup, streamPipelineInitializer);
            }
            throw t;
        }

        Channel udpChannel = initBind.channel();
        ChannelPromise connectPromise = udpChannel.newPromise();
        AtomicBoolean decided = new AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicReference<java.util.concurrent.ScheduledFuture<?>> timeoutRef =
            new java.util.concurrent.atomic.AtomicReference<>();

        Runnable cancelTimeout = () -> {
            java.util.concurrent.ScheduledFuture<?> sf = timeoutRef.getAndSet(null);
            if (sf != null) {
                sf.cancel(false);
            }
        };

        Runnable triggerFallback = () -> {
            cancelTimeout.run();
            if (!TCP_FALLBACK_ENABLED || connectPromise.isDone() || !decided.compareAndSet(false, true)) {
                return;
            }
            LOGGER.info("QUIC connect to {} did not complete in {} ms; falling back to tuned TCP", connectTarget, QUIC_CONNECT_TIMEOUT_MS);
            udpChannel.close();
            connectTcpFallback(connectTarget, workerGroup, streamPipelineInitializer).addListener(tf -> {
                if (tf.isSuccess()) {
                    connectPromise.trySuccess();
                } else {
                    connectPromise.tryFailure(tf.cause());
                }
            });
        };

        // Fast fail-over timer so TCP-only servers never hang for 30s (always cancelled when connectPromise completes).
        if (TCP_FALLBACK_ENABLED && QUIC_CONNECT_TIMEOUT_MS > 0) {
            timeoutRef.set(workerGroup.schedule(triggerFallback, QUIC_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS));
        }

        connectPromise.addListener(f -> {
            cancelTimeout.run();
            if (f.isCancelled()) {
                decided.set(true);
                udpChannel.close();
            }
        });

        initBind.addListener((ChannelFuture bf) -> {
            if (decided.get() || connectPromise.isCancelled() || connectPromise.isDone()) {
                udpChannel.close();
                return;
            }
            if (!bf.isSuccess()) {
                if (TCP_FALLBACK_ENABLED) {
                    triggerFallback.run();
                } else {
                    decided.set(true);
                    connectPromise.tryFailure(bf.cause());
                }
                return;
            }
            QuicChannel.newBootstrap(udpChannel)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) Math.min(Integer.MAX_VALUE, Math.max(1000L, QUIC_CONNECT_TIMEOUT_MS)))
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
                        udpChannel.close();
                        if (TCP_FALLBACK_ENABLED) {
                            triggerFallback.run();
                        } else {
                            decided.set(true);
                            connectPromise.tryFailure(qf.cause());
                        }
                        return;
                    }
                    QuicChannel quicChannel = (QuicChannel) qf.getNow();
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
                                        // TCP fallback already won the race: drop this QUIC stream cleanly without activating Connection twice.
                                        ctx.close();
                                        quicChannel.close().addListener(qcf -> udpChannel.close());
                                        return;
                                    }
                                    cancelTimeout.run();
                                    connectPromise.trySuccess();
                                    ctx.fireChannelActive();
                                }
                            });
                        }
                    }).addListener(sf -> {
                        if (!sf.isSuccess()) {
                            quicChannel.close().addListener(qcf -> udpChannel.close());
                            if (TCP_FALLBACK_ENABLED) {
                                triggerFallback.run();
                            } else {
                                decided.set(true);
                                connectPromise.tryFailure(sf.cause());
                            }
                            return;
                        }
                        QuicStreamChannel stream = (QuicStreamChannel) sf.getNow();
                        if (connectPromise.isCancelled()) {
                            stream.close();
                            quicChannel.close().addListener(qcf -> udpChannel.close());
                            return;
                        }
                        stream.closeFuture().addListener(cf -> {
                            if (!decided.get()) {
                                decided.set(true);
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
     * Tuned TCP fallback used automatically when a peer does not speak KarmaNeoForge QUIC/UDP.
     */
    private static ChannelFuture connectTcpFallback(
        InetSocketAddress target,
        EventLoopGroup workerGroup,
        Consumer<ChannelPipeline> pipelineInitializer
    ) {
        Class<? extends SocketChannel> sockClass = workerGroup instanceof EpollEventLoopGroup
            ? EpollSocketChannel.class
            : NioSocketChannel.class;
        Bootstrap b = new Bootstrap()
            .group(workerGroup)
            .channel(sockClass)
            .option(ChannelOption.SO_RCVBUF, UDP_BUFFER_BYTES)
            .option(ChannelOption.SO_SNDBUF, UDP_BUFFER_BYTES)
            .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10_000)
            .handler(new ChannelInitializer<Channel>() {
                @Override
                protected void initChannel(Channel ch) {
                    try {
                        ch.config().setOption(ChannelOption.TCP_NODELAY, true);
                        ch.config().setWriteBufferWaterMark(WATER_MARK);
                    } catch (ChannelException ignored) {}
                    pipelineInitializer.accept(ch.pipeline());
                }
            });
        ChannelFuture cf = b.connect(target.getAddress(), target.getPort());
        Channel ch = cf.channel();
        ChannelPromise ready = ch.newPromise();
        cf.addListener(f -> {
            if (!f.isSuccess()) {
                ready.tryFailure(f.cause());
            } else {
                ready.trySuccess();
            }
        });
        return ready;
    }

    /**
     * Starts a QUIC/UDP server listener bound explicitly on IPv4 (0.0.0.0:port).
     * When binding a wildcard address, use {@link #startServerDualStack} to also listen on IPv6.
     */
    public static ChannelFuture startServer(
        InetAddress bindAddress,
        int port,
        EventLoopGroup workerGroup,
        Consumer<ChannelPipeline> streamPipelineInitializer
    ) {
        ensureAvailable();
        InternetProtocolFamily family = familyOf(bindAddress);
        QuicCongestionControlAlgorithm cc = congestionAlgorithm();
        LOGGER.info("Starting KarmaNeoForge QUIC/UDP server ({}, {}, TLS 1.3, 0-RTT, cwnd={}, ALPN={}) on {}:{}",
            family, cc, INITIAL_CWND_PACKETS, ALPN_PROTOCOL, bindAddress, port);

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
            .flushStrategy(FlushStrategy.afterNumBytes(FLUSH_BYTES))
            .activeMigration(true)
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

        final EventLoopGroup quicServerWorker = quicGroup(true, workerGroup);
        Bootstrap serverBootstrap = new Bootstrap()
            .group(quicServerWorker)
            .channelFactory(datagramFactory(quicServerWorker, family))
            .option(ChannelOption.SO_REUSEADDR, true)
            .option(ChannelOption.SO_RCVBUF, UDP_BUFFER_BYTES)
            .option(ChannelOption.SO_SNDBUF, UDP_BUFFER_BYTES)
            .option(ChannelOption.RCVBUF_ALLOCATOR, RCV_ALLOCATOR)
            .handler(codec);
        if (quicServerWorker instanceof EpollEventLoopGroup) {
            // Linux kernel spreads incoming QUIC UDP datagrams across CPU cores with SO_REUSEPORT.
            serverBootstrap.option(io.netty.channel.epoll.EpollChannelOption.SO_REUSEPORT, true);
        }
        return serverBootstrap
            .bind(bindAddress, port)
            .syncUninterruptibly();
    }
}
