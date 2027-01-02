package net.neoforged.neoforge.network.quic;

import com.mojang.logging.LogUtils;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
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
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.util.AttributeKey;
import java.nio.ByteBuffer;
import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4SafeDecompressor;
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
import io.netty.incubator.codec.quic.Quic;
import io.netty.incubator.codec.quic.QuicChannel;
import io.netty.incubator.codec.quic.QuicClientCodecBuilder;
import io.netty.incubator.codec.quic.QuicCongestionControlAlgorithm;
import io.netty.incubator.codec.quic.QuicServerCodecBuilder;
import io.netty.incubator.codec.quic.QuicSslContext;
import io.netty.incubator.codec.quic.QuicSslContextBuilder;
import io.netty.incubator.codec.quic.QuicStreamChannel;
import io.netty.incubator.codec.quic.QuicStreamType;
import io.netty.incubator.codec.quic.QuicTokenHandler;
import java.io.File;
import java.io.FileInputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.channels.ClosedChannelException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.ObjIntConsumer;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedTrustManager;
import org.slf4j.Logger;

/**
 * Pure QUIC/UDP (RFC 9000 + TLS 1.3 + BBR + 0-RTT) transport stack for KarmaNeoForge.
 * Vanilla TCP sockets and TCP fallback are completely removed.
 * Supports explicit IPv4 & IPv6 dual-stack, dedicated multi-thread pools, and Linux SO_REUSEPORT.
 */
public final class KarmaQuicTransport {
    private static final Logger LOGGER = LogUtils.getLogger();

    public static final String ALPN_V2 = "karma-mc/2";
    public static final String ALPN_PROTOCOL = "karma-mc/1";
    private static final String[] ALPN_PROTOCOLS = new String[]{ALPN_V2, ALPN_PROTOCOL};
    public static final boolean MULTI_STREAM = Boolean.parseBoolean(System.getProperty("karma.quic.multiStream", "true"));
    public static final int BULK_STREAM_MAGIC = 0x4B4D4332; // "KMC2"
    private static final int BULK_COMPRESSION_THRESHOLD = 256;
    private static final int BULK_MAX_FRAME_SIZE = 8 * 1024 * 1024;
    private static final long BULK_MAX_EXPANSION_RATIO = 64L;
    private static final long BULK_MIN_EXPANSION_BUDGET = 65536L;
    private static final long BULK_OPEN_BASE_BACKOFF_MS = 500L;
    private static final long BULK_OPEN_MAX_BACKOFF_MS = 30_000L;
    private static final int BULK_OPEN_MAX_SHIFT = 6;
    private static final LZ4Compressor BULK_LZ4_COMPRESSOR = LZ4Factory.fastestInstance().fastCompressor();
    private static final LZ4SafeDecompressor BULK_LZ4_DECOMPRESSOR = LZ4Factory.fastestInstance().safeDecompressor();
    private static final AttributeKey<Consumer<ByteBuf>> BULK_RECEIVER_ATTR = AttributeKey.valueOf("karma.quic.bulkReceiver");
    private static final AttributeKey<ObjIntConsumer<ByteBuf>> BULK_EPOCH_RECEIVER_ATTR = AttributeKey.valueOf("karma.quic.bulkEpochReceiver");
    private static final AttributeKey<AtomicReference<QuicStreamChannel>> BULK_STREAM_REF =
        AttributeKey.valueOf("karma.quic.bulkStreamRef");
    private static final AttributeKey<AtomicReference<QuicStreamChannel>> CLIENT_ACTIVE_BULK_ATTR =
        AttributeKey.valueOf("karma.quic.clientActiveBulk");
    private static final AttributeKey<AtomicBoolean> SERVER_MAIN_STREAM_ATTR =
        AttributeKey.valueOf("karma.quic.serverMainStream");
    private static final AttributeKey<AtomicBoolean> BULK_OPENING_ATTR = AttributeKey.valueOf("karma.quic.bulkOpening");
    private static final AttributeKey<AtomicInteger> BULK_OPEN_FAILURES_ATTR = AttributeKey.valueOf("karma.quic.bulkOpenFailures");
    private static final AttributeKey<AtomicLong> BULK_OPEN_RETRY_AFTER_ATTR = AttributeKey.valueOf("karma.quic.bulkOpenRetryAfter");
    private static final AttributeKey<AtomicInteger> BULK_GEN_ATTR =
        AttributeKey.valueOf("karma.quic.bulkGen");
    private static final int READ_TIMEOUT_SEC = Integer.parseInt(System.getProperty("neoforge.readTimeout", "120"));
    private static final long IDLE_TIMEOUT_MS = Math.max(10_000L, READ_TIMEOUT_SEC * 1000L);
    private static final int QUIC_CONNECT_TIMEOUT_MS = Integer.getInteger("karma.quic.connectTimeoutMs", 10_000);
    private static final long INITIAL_MAX_DATA = 16L * 1024L * 1024L;          // 16 MiB connection window
    private static final long INITIAL_MAX_STREAM_DATA = 4L * 1024L * 1024L;    // 4 MiB per-stream window
    private static final long SERVER_MAX_STREAMS_BIDI = 1L;
    private static final long SERVER_MAX_STREAMS_UNI = 0L;
    private static final long CLIENT_MAX_STREAMS_BIDI = 0L;
    private static final long CLIENT_MAX_STREAMS_UNI = 2L;
    private static final long INITIAL_CWND_PACKETS = Long.parseLong(System.getProperty("karma.quic.initialCwnd", "32"));
    private static final long MAX_ACK_DELAY_MS = Long.parseLong(System.getProperty("karma.quic.maxAckDelayMs", "2"));
    private static final int ACK_DELAY_EXPONENT = 3;
    private static final int LOCAL_CID_LENGTH = 8;
    private static final int FLUSH_BYTES = Integer.getInteger("karma.quic.flushBytes", 0);
    private static final int FLUSH_PACKETS = Integer.getInteger("karma.quic.flushPackets", 0);
    private static final int UDP_BUFFER_BYTES = 4 * 1024 * 1024;
    private static final int MAX_RECV_UDP_PAYLOAD = 1472;
    private static final int MAX_SEND_UDP_PAYLOAD = 1350;
    private static final boolean DISCOVER_PMTU = Boolean.parseBoolean(System.getProperty("karma.quic.pmtu", "true"));
    private static final boolean USE_CUBIC = "cubic".equalsIgnoreCase(System.getProperty("karma.quic.cc", "bbr"));
    public static final boolean DOUBLE_ENCRYPT = Boolean.parseBoolean(System.getProperty("karma.quic.doubleEncrypt", "false"));
    private static final WriteBufferWaterMark WATER_MARK = new WriteBufferWaterMark(512 * 1024, 2 * 1024 * 1024);
    private static final FixedRecvByteBufAllocator RCV_ALLOCATOR = new FixedRecvByteBufAllocator(2048);
    private static final byte[] PIN_SHA256_BYTES = parsePinSha256(System.getProperty("karma.quic.pinSha256"));
    private static final Set<QuicChannel> ACTIVE_SERVER_QUIC_CHANNELS = ConcurrentHashMap.newKeySet();
    private static final HmacQuicTokenHandler SERVER_TOKEN_HANDLER = new HmacQuicTokenHandler();
    private static final AtomicBoolean SHUTDOWN_HOOK_REGISTERED = new AtomicBoolean(false);
    private static final HexFormat HEX = HexFormat.of();

    private static volatile QuicSslContext CLIENT_SSL_CONTEXT;
    private static volatile QuicSslContext SERVER_SSL_CONTEXT;
    private static volatile String SERVER_CERT_SPKI_SHA256;
    private static volatile EventLoopGroup QUIC_CLIENT_GROUP;
    private static volatile EventLoopGroup QUIC_SERVER_GROUP;
    private static final int QUIC_THREADS = Math.max(1, Math.min(16, Integer.getInteger(
        "karma.quic.threads",
        Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors()))
    )));

    private KarmaQuicTransport() {}

    private static byte[] parsePinSha256(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String cleaned = raw.trim();
        if (cleaned.regionMatches(true, 0, "sha256/", 0, 7)) {
            cleaned = cleaned.substring(7);
        }
        cleaned = cleaned.replace(":", "").replace(" ", "");
        if (cleaned.length() != 64) {
            throw new IllegalArgumentException("Invalid karma.quic.pinSha256 (expected 64 hex chars): " + raw);
        }
        return HEX.parseHex(cleaned);
    }

    private static byte[] spkiSha256Bytes(Certificate cert) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return md.digest(cert.getPublicKey().getEncoded());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String spkiSha256FromCertFile(File certFile) throws Exception {
        try (FileInputStream in = new FileInputStream(certFile)) {
            Certificate cert = CertificateFactory.getInstance("X.509").generateCertificate(in);
            return HEX.formatHex(spkiSha256Bytes(cert));
        }
    }

    private static QuicChannel unwrapQuicChannel(Channel ch) {
        if (ch instanceof QuicStreamChannel qsc) {
            return qsc.parent();
        }
        if (ch instanceof QuicChannel qc) {
            return qc;
        }
        return null;
    }

    public static String negotiatedAlpn(Channel ch) {
        QuicChannel qc = unwrapQuicChannel(ch);
        if (qc == null) {
            return null;
        }
        SSLEngine engine = qc.sslEngine();
        if (engine == null) {
            return null;
        }
        return engine.getApplicationProtocol();
    }

    public static boolean isAlpnV2(Channel ch) {
        return ALPN_V2.equals(negotiatedAlpn(ch));
    }

    /**
     * Extracts the lowercase hex SHA-256 digest of the server certificate SPKI from a QuicChannel
     * or QuicStreamChannel (peer certificate on client, local certificate on server).
     */
    public static String peerCertSpkiSha256(Channel ch) {
        QuicChannel qc = unwrapQuicChannel(ch);
        if (qc == null) {
            return null;
        }
        SSLEngine engine = qc.sslEngine();
        if (engine == null) {
            return null;
        }
        try {
            if (engine.getUseClientMode()) {
                Certificate[] peerCerts = engine.getSession().getPeerCertificates();
                if (peerCerts != null && peerCerts.length > 0) {
                    return HEX.formatHex(spkiSha256Bytes(peerCerts[0]));
                }
                return null;
            }
            Certificate[] localCerts = engine.getSession().getLocalCertificates();
            if (localCerts != null && localCerts.length > 0) {
                return HEX.formatHex(spkiSha256Bytes(localCerts[0]));
            }
            return SERVER_CERT_SPKI_SHA256;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Returns true iff client-side certificate SPKI pinning is configured and matches the peer cert.
     */
    public static boolean isPeerCertPinned(Channel ch) {
        if (PIN_SHA256_BYTES == null) {
            return false;
        }
        QuicChannel qc = unwrapQuicChannel(ch);
        if (qc == null) {
            return false;
        }
        SSLEngine engine = qc.sslEngine();
        if (engine == null || !engine.getUseClientMode()) {
            return false;
        }
        try {
            Certificate[] peerCerts = engine.getSession().getPeerCertificates();
            if (peerCerts == null || peerCerts.length == 0) {
                return false;
            }
            return MessageDigest.isEqual(spkiSha256Bytes(peerCerts[0]), PIN_SHA256_BYTES);
        } catch (Exception e) {
            return false;
        }
    }

    public static void ensureAvailable() {
        Quic.ensureAvailability();
    }

    private static EventLoopGroup quicGroup(boolean server, EventLoopGroup fallback) {
        if (fallback != null) {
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
                if (SHUTDOWN_HOOK_REGISTERED.compareAndSet(false, true)) {
                    Runtime.getRuntime().addShutdownHook(new Thread(KarmaQuicTransport::shutdown, "Karma-QUIC-Shutdown"));
                }
                LOGGER.info("Initialized {} dedicated multi-thread QUIC pool ({} threads)", prefix, QUIC_THREADS);
            }
            return existing;
        }
    }

    /**
     * Closes active server QUIC channels and awaits their close futures briefly (up to {@code awaitMillis}).
     */
    public static void closeActiveServerChannels(long awaitMillis) {
        if (ACTIVE_SERVER_QUIC_CHANNELS.isEmpty()) {
            return;
        }
        List<ChannelFuture> futures = new ArrayList<>();
        for (QuicChannel qc : ACTIVE_SERVER_QUIC_CHANNELS) {
            if (qc.isOpen()) {
                qc.flush();
                futures.add(qc.close());
            }
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, awaitMillis));
        for (ChannelFuture f : futures) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingMs <= 0L) {
                break;
            }
            f.awaitUninterruptibly(remainingMs, TimeUnit.MILLISECONDS);
        }
    }

    /**
     * Gracefully shuts down any standalone QUIC EventLoopGroups allocated by this transport.
     */
    public static void shutdown() {
        closeActiveServerChannels(250L);
        EventLoopGroup client;
        EventLoopGroup server;
        synchronized (KarmaQuicTransport.class) {
            client = QUIC_CLIENT_GROUP;
            QUIC_CLIENT_GROUP = null;
            server = QUIC_SERVER_GROUP;
            QUIC_SERVER_GROUP = null;
        }
        if (client != null) {
            client.shutdownGracefully(0, 2, TimeUnit.SECONDS);
        }
        if (server != null) {
            server.shutdownGracefully(0, 2, TimeUnit.SECONDS);
        }
    }

    private static QuicCongestionControlAlgorithm congestionAlgorithm() {
        return USE_CUBIC ? QuicCongestionControlAlgorithm.CUBIC : QuicCongestionControlAlgorithm.BBR;
    }

    /**
     * Registers the client-side receiver callback for KMC2 unidirectional bulk chunk frames
     * arriving on the same QuicChannel as the given main stream.
     */
    public static void setBulkFrameReceiver(QuicStreamChannel mainStream, Consumer<ByteBuf> receiver) {
        if (mainStream.parent() != null) {
            mainStream.parent().attr(BULK_RECEIVER_ATTR).set(receiver);
        }
    }

    /**
     * Registers an epoch-aware client-side receiver callback for KMC2 bulk frames
     * ({@code epoch == -1} for legacy {@code karma-mc/1} frames without an epoch header).
     */
    public static void setBulkFrameReceiver(QuicStreamChannel mainStream, ObjIntConsumer<ByteBuf> receiver) {
        if (mainStream.parent() != null) {
            mainStream.parent().attr(BULK_EPOCH_RECEIVER_ATTR).set(receiver);
        }
    }

    /**
     * Flushes any pending writes on the active KMC2 bulk stream associated with the given main stream.
     */
    public static void flushBulkStream(QuicStreamChannel mainStream) {
        if (mainStream == null || mainStream.parent() == null) {
            return;
        }
        AtomicReference<QuicStreamChannel> ref = mainStream.parent().attr(BULK_STREAM_REF).get();
        if (ref != null) {
            QuicStreamChannel bulk = ref.get();
            if (bulk != null && bulk.isActive()) {
                bulk.flush();
            }
        }
    }

    /**
     * Closes the active KMC2 bulk stream (if any) on the given main stream's QuicChannel,
     * e.g. when leaving PLAY state to prevent stale chunks from crossing into a new session.
     */
    public static void closeBulkStream(QuicStreamChannel mainStream) {
        if (mainStream == null || mainStream.parent() == null) {
            return;
        }
        QuicChannel parent = mainStream.parent();
        getOrInitBulkGen(parent).incrementAndGet();
        AtomicReference<QuicStreamChannel> ref = parent.attr(BULK_STREAM_REF).get();
        if (ref != null) {
            QuicStreamChannel existing = ref.getAndSet(null);
            if (existing != null) {
                existing.close();
            }
        }
        AtomicReference<QuicStreamChannel> clientRef = parent.attr(CLIENT_ACTIVE_BULK_ATTR).get();
        if (clientRef != null) {
            QuicStreamChannel existingClient = clientRef.getAndSet(null);
            if (existingClient != null) {
                existingClient.close();
            }
        }
    }

    /**
     * Checks whether the KMC2 bulk stream is open and writable right now without encoding
     * a packet twice; kicks off async stream creation when needed.
     */
    public static boolean canSendBulkFrame(QuicStreamChannel mainStream) {
        if (!MULTI_STREAM || mainStream == null || !mainStream.isActive()) {
            return false;
        }
        QuicChannel parent = mainStream.parent();
        if (parent == null || !parent.isActive()) {
            return false;
        }
        AtomicReference<QuicStreamChannel> ref = getOrInitBulkRef(parent);
        QuicStreamChannel bulk = ref.get();
        if (bulk == null || !bulk.isActive()) {
            ensureBulkStreamOpening(parent, ref);
            return false;
        }
        return bulk.isWritable();
    }

    private static AtomicReference<QuicStreamChannel> getOrInitBulkRef(QuicChannel parent) {
        AtomicReference<QuicStreamChannel> ref = parent.attr(BULK_STREAM_REF).get();
        if (ref == null) {
            ref = new AtomicReference<>();
            AtomicReference<QuicStreamChannel> existing = parent.attr(BULK_STREAM_REF).setIfAbsent(ref);
            if (existing != null) {
                ref = existing;
            }
        }
        return ref;
    }

    private static AtomicInteger getOrInitBulkGen(QuicChannel parent) {
        AtomicInteger gen = parent.attr(BULK_GEN_ATTR).get();
        if (gen == null) {
            gen = new AtomicInteger();
            AtomicInteger existing = parent.attr(BULK_GEN_ATTR).setIfAbsent(gen);
            if (existing != null) {
                gen = existing;
            }
        }
        return gen;
    }

    private static AtomicInteger getOrInitBulkFailures(QuicChannel parent) {
        AtomicInteger failures = parent.attr(BULK_OPEN_FAILURES_ATTR).get();
        if (failures == null) {
            failures = new AtomicInteger();
            AtomicInteger existing = parent.attr(BULK_OPEN_FAILURES_ATTR).setIfAbsent(failures);
            if (existing != null) {
                failures = existing;
            }
        }
        return failures;
    }

    private static AtomicLong getOrInitBulkRetryAfter(QuicChannel parent) {
        AtomicLong retryAfter = parent.attr(BULK_OPEN_RETRY_AFTER_ATTR).get();
        if (retryAfter == null) {
            retryAfter = new AtomicLong();
            AtomicLong existing = parent.attr(BULK_OPEN_RETRY_AFTER_ATTR).setIfAbsent(retryAfter);
            if (existing != null) {
                retryAfter = existing;
            }
        }
        return retryAfter;
    }

    private static void recordBulkOpenFailure(QuicChannel parent) {
        int failCount = Math.min(BULK_OPEN_MAX_SHIFT, getOrInitBulkFailures(parent).incrementAndGet());
        long delayMs = Math.min(BULK_OPEN_MAX_BACKOFF_MS, BULK_OPEN_BASE_BACKOFF_MS << Math.max(0, failCount - 1));
        getOrInitBulkRetryAfter(parent).set(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMs));
    }

    private static void ensureBulkStreamOpening(QuicChannel parent, AtomicReference<QuicStreamChannel> ref) {
        long retryAfter = getOrInitBulkRetryAfter(parent).get();
        if (retryAfter != 0L && System.nanoTime() < retryAfter) {
            return;
        }
        AtomicBoolean opening = parent.attr(BULK_OPENING_ATTR).get();
        if (opening == null) {
            opening = new AtomicBoolean(false);
            AtomicBoolean existingFlag = parent.attr(BULK_OPENING_ATTR).setIfAbsent(opening);
            if (existingFlag != null) {
                opening = existingFlag;
            }
        }
        if (opening.compareAndSet(false, true)) {
            final AtomicInteger genCounter = getOrInitBulkGen(parent);
            final int expectedGen = genCounter.get();
            final AtomicBoolean openingFlag = opening;
            try {
                parent.createStream(QuicStreamType.UNIDIRECTIONAL, new ChannelInitializer<QuicStreamChannel>() {
                    @Override
                    protected void initChannel(QuicStreamChannel ch) {
                        ch.config().setWriteBufferWaterMark(WATER_MARK);
                    }
                }).addListener(sf -> {
                    if (!sf.isSuccess()) {
                        recordBulkOpenFailure(parent);
                        openingFlag.set(false);
                        return;
                    }
                    QuicStreamChannel created = (QuicStreamChannel) sf.getNow();
                    created.closeFuture().addListener(cf -> ref.compareAndSet(created, null));
                    if (genCounter.get() != expectedGen || !parent.isActive()) {
                        openingFlag.set(false);
                        created.close();
                        return;
                    }
                    try {
                        created.writeAndFlush(Unpooled.copyInt(BULK_STREAM_MAGIC)).addListener(wf -> {
                            try {
                                if (wf.isSuccess() && created.isActive() && parent.isActive() && genCounter.get() == expectedGen) {
                                    getOrInitBulkFailures(parent).set(0);
                                    getOrInitBulkRetryAfter(parent).set(0L);
                                    ref.set(created);
                                    if (genCounter.get() != expectedGen || !created.isActive() || !parent.isActive()) {
                                        if (ref.compareAndSet(created, null)) {
                                            created.close();
                                        }
                                    } else {
                                        LOGGER.debug("Opened KarmaNeoForge KMC2 bulk QUIC stream {} for {}", created.streamId(), parent.remoteSocketAddress());
                                    }
                                } else {
                                    recordBulkOpenFailure(parent);
                                    ref.compareAndSet(created, null);
                                    created.close();
                                }
                            } finally {
                                openingFlag.set(false);
                            }
                        });
                    } catch (Throwable t) {
                        recordBulkOpenFailure(parent);
                        openingFlag.set(false);
                        created.close();
                    }
                });
            } catch (Throwable t) {
                recordBulkOpenFailure(parent);
                openingFlag.set(false);
            }
        }
    }

    /**
     * Attempts to send an owned ByteBuf that reserves {@code headroom} leading bytes
     * ({@code 12} for {@code karma-mc/2} with epoch, {@code 8} for {@code karma-mc/1})
     * so incompressible payloads avoid a second copy.
     * Ownership of {@code frameWithHeadroom} ALWAYS transfers to this method (it is released
     * on every path). Offloads LZ4 compression onto {@code bulk.eventLoop()} when called off-loop.
     * Returns the write {@link ChannelFuture} if queued, or {@code null} if the caller should
     * fall back to the main stream.
     */
    public static ChannelFuture trySendBulkFrameOwned(
        QuicStreamChannel mainStream,
        ByteBuf frameWithHeadroom,
        int headroom,
        boolean hasEpoch,
        int epoch,
        boolean flush
    ) {
        if (!MULTI_STREAM || mainStream == null || !mainStream.isActive()) {
            frameWithHeadroom.release();
            return null;
        }
        QuicChannel parent = mainStream.parent();
        if (parent == null || !parent.isActive()) {
            frameWithHeadroom.release();
            return null;
        }
        int uncompressedLen = frameWithHeadroom.readableBytes() - headroom;
        if (uncompressedLen <= 0 || uncompressedLen > BULK_MAX_FRAME_SIZE - headroom) {
            frameWithHeadroom.release();
            return null;
        }
        AtomicReference<QuicStreamChannel> ref = getOrInitBulkRef(parent);
        QuicStreamChannel bulk = ref.get();
        if (bulk == null || !bulk.isActive()) {
            frameWithHeadroom.release();
            ensureBulkStreamOpening(parent, ref);
            return null;
        }
        if (!bulk.isWritable()) {
            frameWithHeadroom.release();
            return null;
        }
        if (bulk.eventLoop().inEventLoop()) {
            return encodeAndWriteBulkOwned(bulk, frameWithHeadroom, headroom, hasEpoch, epoch, uncompressedLen, flush, null);
        }
        ChannelPromise promise = bulk.newPromise();
        try {
            bulk.eventLoop().execute(() ->
                encodeAndWriteBulkOwned(bulk, frameWithHeadroom, headroom, hasEpoch, epoch, uncompressedLen, flush, promise)
            );
            return promise;
        } catch (RejectedExecutionException ex) {
            frameWithHeadroom.release();
            return null;
        }
    }

    private static ChannelFuture encodeAndWriteBulkOwned(
        QuicStreamChannel bulk,
        ByteBuf frameWithHeadroom,
        int headroom,
        boolean hasEpoch,
        int epoch,
        int uncompressedLen,
        boolean flush,
        ChannelPromise promise
    ) {
        if (!bulk.isActive()) {
            frameWithHeadroom.release();
            if (promise != null) {
                promise.tryFailure(new ClosedChannelException());
                return promise;
            }
            return null;
        }
        int headerBase = frameWithHeadroom.readerIndex();
        int payloadStart = headerBase + headroom;
        int lenFieldOffset = hasEpoch ? 8 : 4;
        ByteBuf toSend = null;
        ByteBuf compressed = null;
        ByteBuf scratch = null;
        try {
            if (uncompressedLen < BULK_COMPRESSION_THRESHOLD) {
                frameWithHeadroom.setInt(headerBase, lenFieldOffset + uncompressedLen);
                if (hasEpoch) {
                    frameWithHeadroom.setInt(headerBase + 4, epoch);
                    frameWithHeadroom.setInt(headerBase + 8, 0);
                } else {
                    frameWithHeadroom.setInt(headerBase + 4, 0);
                }
                toSend = frameWithHeadroom;
                frameWithHeadroom = null;
            } else {
                int maxCompressed = BULK_LZ4_COMPRESSOR.maxCompressedLength(uncompressedLen);
                compressed = bulk.alloc().directBuffer(headroom + maxCompressed);
                compressed.writerIndex(headroom);
                ByteBuffer src;
                if (frameWithHeadroom.nioBufferCount() == 1) {
                    src = frameWithHeadroom.nioBuffer(payloadStart, uncompressedLen);
                } else {
                    scratch = bulk.alloc().directBuffer(uncompressedLen);
                    scratch.writeBytes(frameWithHeadroom, payloadStart, uncompressedLen);
                    src = scratch.internalNioBuffer(0, uncompressedLen);
                }
                ByteBuffer dst = compressed.internalNioBuffer(headroom, maxCompressed);
                int dstStart = dst.position();
                BULK_LZ4_COMPRESSOR.compress(src, dst);
                int compressedLen = dst.position() - dstStart;
                if (compressedLen >= uncompressedLen) {
                    // Incompressible: write header into reserved headroom for zero-copy send.
                    compressed.release();
                    compressed = null;
                    frameWithHeadroom.setInt(headerBase, lenFieldOffset + uncompressedLen);
                    if (hasEpoch) {
                        frameWithHeadroom.setInt(headerBase + 4, epoch);
                        frameWithHeadroom.setInt(headerBase + 8, 0);
                    } else {
                        frameWithHeadroom.setInt(headerBase + 4, 0);
                    }
                    toSend = frameWithHeadroom;
                    frameWithHeadroom = null;
                } else {
                    compressed.setInt(0, lenFieldOffset + compressedLen);
                    if (hasEpoch) {
                        compressed.setInt(4, epoch);
                        compressed.setInt(8, uncompressedLen);
                    } else {
                        compressed.setInt(4, uncompressedLen);
                    }
                    compressed.writerIndex(headroom + compressedLen);
                    toSend = compressed;
                    compressed = null;
                }
            }
            ByteBuf outgoing = toSend;
            toSend = null;
            if (promise != null) {
                return flush ? bulk.writeAndFlush(outgoing, promise) : bulk.write(outgoing, promise);
            }
            return flush ? bulk.writeAndFlush(outgoing) : bulk.write(outgoing);
        } catch (Throwable t) {
            if (toSend != null) {
                toSend.release();
            }
            if (compressed != null) {
                compressed.release();
            }
            LOGGER.debug("Bulk QUIC chunk send failed, falling back to main stream: {}", t.toString());
            if (promise != null) {
                promise.tryFailure(t);
                return promise;
            }
            return null;
        } finally {
            if (frameWithHeadroom != null) {
                frameWithHeadroom.release();
            }
            if (scratch != null) {
                scratch.release();
            }
        }
    }

    /**
     * Attempts to send a raw serialized PLAY chunk packet over the dedicated unidirectional
     * KMC2 QUIC bulk stream to eliminate Head-of-Line blocking against movement/combat/chat.
     * Ownership of {@code rawPayload} stays with the caller (it is never released here).
     * Returns {@code true} if the frame was queued on the bulk stream, or {@code false} if
     * the caller should fall back to sending on the main stream.
     */
    public static boolean trySendBulkFrame(QuicStreamChannel mainStream, ByteBuf rawPayload, boolean flush) {
        if (!MULTI_STREAM || mainStream == null || !mainStream.isActive()) {
            return false;
        }
        QuicChannel parent = mainStream.parent();
        if (parent == null || !parent.isActive()) {
            return false;
        }
        boolean hasEpoch = isAlpnV2(parent);
        int headroom = hasEpoch ? 12 : 8;
        int uncompressedLen = rawPayload.readableBytes();
        if (uncompressedLen <= 0 || uncompressedLen > BULK_MAX_FRAME_SIZE - headroom) {
            return false;
        }

        AtomicReference<QuicStreamChannel> ref = getOrInitBulkRef(parent);
        QuicStreamChannel bulk = ref.get();
        if (bulk == null || !bulk.isActive()) {
            ensureBulkStreamOpening(parent, ref);
            return false;
        }
        if (!bulk.isWritable()) {
            return false;
        }

        ByteBuf owned = bulk.alloc().directBuffer(headroom + uncompressedLen);
        owned.writerIndex(headroom);
        owned.writeBytes(rawPayload, rawPayload.readerIndex(), uncompressedLen);
        ChannelFuture wf = trySendBulkFrameOwned(mainStream, owned, headroom, hasEpoch, 0, flush);
        if (wf == null) {
            return false;
        }
        wf.addListener(f -> {
            if (!f.isSuccess()) {
                bulk.close();
            }
        });
        return true;
    }

    /**
     * Decompresses a KMC2 bulk frame body ({@code [int uncompressedLen][bytes]}) into a new
     * ByteBuf owned by the caller.
     */
    public static ByteBuf decodeBulkFrame(ChannelHandlerContext ctx, ByteBuf frame) {
        if (frame.readableBytes() < 4) {
            throw new IllegalArgumentException("Truncated KMC2 bulk frame header");
        }
        int uncompressedLen = frame.readInt();
        int compressedLen = frame.readableBytes();
        if (uncompressedLen == 0) {
            if (compressedLen == 0) {
                throw new IllegalArgumentException("Empty KMC2 bulk frame");
            }
            return frame.readRetainedSlice(compressedLen);
        }
        if (uncompressedLen < 0 || uncompressedLen > BULK_MAX_FRAME_SIZE) {
            throw new IllegalArgumentException("Invalid KMC2 uncompressed length: " + uncompressedLen);
        }
        if (compressedLen <= 0 || (long) uncompressedLen > Math.max(BULK_MIN_EXPANSION_BUDGET, compressedLen * BULK_MAX_EXPANSION_RATIO)) {
            throw new IllegalArgumentException("Rejected KMC2 LZ4 expansion ratio: compressed=" + compressedLen + ", uncompressed=" + uncompressedLen);
        }
        ByteBuf out = ctx.alloc().directBuffer(uncompressedLen);
        ByteBuf scratch = null;
        try {
            ByteBuffer src;
            if (frame.nioBufferCount() == 1) {
                src = frame.nioBuffer(frame.readerIndex(), compressedLen);
                frame.skipBytes(compressedLen);
            } else {
                scratch = ctx.alloc().directBuffer(compressedLen);
                frame.readBytes(scratch, compressedLen);
                src = scratch.internalNioBuffer(0, compressedLen);
            }
            ByteBuffer dst = out.internalNioBuffer(0, uncompressedLen);
            int dstStart = dst.position();
            int actual = BULK_LZ4_DECOMPRESSOR.decompress(src, src.position(), compressedLen, dst, dstStart, uncompressedLen);
            if (actual != uncompressedLen) {
                throw new IllegalArgumentException("KMC2 LZ4 size mismatch: expected " + uncompressedLen + ", got " + actual);
            }
            out.writerIndex(actual);
            return out;
        } catch (Throwable t) {
            out.release();
            throw t;
        } finally {
            if (scratch != null) {
                scratch.release();
            }
        }
    }

    private static ChannelInitializer<QuicStreamChannel> clientBulkStreamInitializer() {
        return new ChannelInitializer<>() {
            @Override
            protected void initChannel(QuicStreamChannel ch) {
                if (ch.type() != QuicStreamType.UNIDIRECTIONAL) {
                    ch.close();
                    return;
                }
                QuicChannel parent = ch.parent();
                if (parent == null) {
                    ch.close();
                    return;
                }
                AtomicReference<QuicStreamChannel> activeRef = parent.attr(CLIENT_ACTIVE_BULK_ATTR).get();
                if (activeRef == null) {
                    activeRef = new AtomicReference<>();
                    AtomicReference<QuicStreamChannel> existing = parent.attr(CLIENT_ACTIVE_BULK_ATTR).setIfAbsent(activeRef);
                    if (existing != null) {
                        activeRef = existing;
                    }
                }
                if (!activeRef.compareAndSet(null, ch)) {
                    LOGGER.warn("Closing extra unidirectional QUIC stream {} (KMC2 bulk stream already active)", ch.streamId());
                    ch.close();
                    return;
                }
                final AtomicReference<QuicStreamChannel> ref = activeRef;
                ch.closeFuture().addListener(cf -> ref.compareAndSet(ch, null));
                ch.pipeline().addLast("karma_kmc2_magic", new io.netty.handler.codec.ByteToMessageDecoder() {
                    @Override
                    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
                        if (in.readableBytes() < 4) {
                            return;
                        }
                        int magic = in.readInt();
                        if (magic != BULK_STREAM_MAGIC) {
                            LOGGER.warn("Closing unexpected QUIC unidirectional stream (bad magic: 0x{})", Integer.toHexString(magic));
                            ctx.close();
                            return;
                        }
                        final boolean isV2 = isAlpnV2(ch);
                        ctx.pipeline().addAfter(ctx.name(), "karma_kmc2_framer",
                            new LengthFieldBasedFrameDecoder(BULK_MAX_FRAME_SIZE, 0, 4, 0, 4));
                        ctx.pipeline().addAfter("karma_kmc2_framer", "karma_kmc2_handler", new SimpleChannelInboundHandler<ByteBuf>() {
                            @Override
                            protected void channelRead0(ChannelHandlerContext hctx, ByteBuf frame) {
                                QuicChannel qc = ch.parent();
                                if (qc == null) {
                                    return;
                                }
                                ObjIntConsumer<ByteBuf> epochReceiver = qc.attr(BULK_EPOCH_RECEIVER_ATTR).get();
                                Consumer<ByteBuf> receiver = epochReceiver == null ? qc.attr(BULK_RECEIVER_ATTR).get() : null;
                                if (epochReceiver == null && receiver == null) {
                                    return;
                                }
                                int epoch = -1;
                                if (isV2) {
                                    if (frame.readableBytes() < 8) {
                                        throw new IllegalArgumentException("Truncated KMC2 v2 bulk frame header");
                                    }
                                    epoch = frame.readInt();
                                }
                                ByteBuf payload = decodeBulkFrame(hctx, frame);
                                try {
                                    if (epochReceiver != null) {
                                        epochReceiver.accept(payload, epoch);
                                    } else {
                                        receiver.accept(payload);
                                    }
                                } catch (Throwable t) {
                                    LOGGER.error("Failed to dispatch KMC2 bulk chunk frame", t);
                                } finally {
                                    payload.release();
                                }
                            }

                            @Override
                            public void exceptionCaught(ChannelHandlerContext hctx, Throwable cause) {
                                LOGGER.warn("Closing KMC2 bulk QUIC stream due to error: {}", cause.toString());
                                hctx.close();
                            }
                        });
                        ctx.pipeline().remove(this);
                    }
                });
            }
        };
    }

    private static FlushStrategy flushStrategy() {
        if (FLUSH_BYTES > 0) {
            return FlushStrategy.afterNumBytes(FLUSH_BYTES);
        }
        if (FLUSH_PACKETS > 0) {
            return FlushStrategy.afterNumPackets(FLUSH_PACKETS);
        }
        return FlushStrategy.DEFAULT;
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

    private static final class PinningTrustManager extends X509ExtendedTrustManager {
        private final byte[] expectedSpkiSha256;

        PinningTrustManager(byte[] expectedSpkiSha256) {
            this.expectedSpkiSha256 = expectedSpkiSha256;
        }

        private void verifyChain(X509Certificate[] chain) throws CertificateException {
            if (chain == null || chain.length == 0) {
                throw new CertificateException("Server presented empty TLS certificate chain");
            }
            byte[] actual = spkiSha256Bytes(chain[0]);
            if (!MessageDigest.isEqual(actual, this.expectedSpkiSha256)) {
                throw new CertificateException(
                    "QUIC server certificate SPKI pin mismatch: expected " + HEX.formatHex(this.expectedSpkiSha256)
                        + ", got " + HEX.formatHex(actual)
                );
            }
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException("Client certificates not supported");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            throw new CertificateException("Client certificates not supported");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            throw new CertificateException("Client certificates not supported");
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            verifyChain(chain);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            verifyChain(chain);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            verifyChain(chain);
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }

    /**
     * Stateless HMAC-SHA256 QUIC Retry token handler binding client IP, monotonic timestamp (10s TTL),
     * and original destination connection ID.
     * Wire layout: {@code [long issuedAtNanos (8)][byte[32] hmac][byte[] odcid]}.
     */
    private static final class HmacQuicTokenHandler implements QuicTokenHandler {
        private static final int TIMESTAMP_LEN = 8;
        private static final int MAC_LEN = 32;
        private static final int HEADER_LEN = TIMESTAMP_LEN + MAC_LEN;
        private static final long TOKEN_TTL_NANOS = TimeUnit.SECONDS.toNanos(10);
        private static final int MAX_TOKEN_LEN = HEADER_LEN + Quic.MAX_CONN_ID_LEN;

        private final SecretKeySpec keySpec;
        private final ThreadLocal<Mac> macLocal;

        HmacQuicTokenHandler() {
            byte[] secret = new byte[32];
            new SecureRandom().nextBytes(secret);
            this.keySpec = new SecretKeySpec(secret, "HmacSHA256");
            this.macLocal = ThreadLocal.withInitial(() -> {
                try {
                    Mac mac = Mac.getInstance("HmacSHA256");
                    mac.init(this.keySpec);
                    return mac;
                } catch (Exception e) {
                    throw new IllegalStateException("HmacSHA256 unavailable", e);
                }
            });
        }

        private byte[] computeMac(long issuedAtNanos, byte[] ip, byte[] odcid) {
            Mac mac = this.macLocal.get();
            mac.reset();
            for (int i = 56; i >= 0; i -= 8) {
                mac.update((byte) (issuedAtNanos >>> i));
            }
            mac.update((byte) ip.length);
            mac.update(ip);
            mac.update((byte) odcid.length);
            mac.update(odcid);
            return mac.doFinal();
        }

        @Override
        public boolean writeToken(ByteBuf out, ByteBuf dcid, InetSocketAddress address) {
            if (address == null || address.getAddress() == null) {
                return false;
            }
            int dcidLen = dcid.readableBytes();
            if (dcidLen <= 0 || dcidLen > Quic.MAX_CONN_ID_LEN || out.writableBytes() < HEADER_LEN + dcidLen) {
                return false;
            }
            byte[] ip = address.getAddress().getAddress();
            byte[] odcid = new byte[dcidLen];
            dcid.getBytes(dcid.readerIndex(), odcid);
            long issuedAtNanos = System.nanoTime();
            byte[] digest = computeMac(issuedAtNanos, ip, odcid);
            out.writeLong(issuedAtNanos);
            out.writeBytes(digest);
            out.writeBytes(odcid);
            return true;
        }

        @Override
        public int validateToken(ByteBuf token, InetSocketAddress address) {
            if (address == null || address.getAddress() == null) {
                return -1;
            }
            int total = token.readableBytes();
            if (total <= HEADER_LEN || total > MAX_TOKEN_LEN) {
                return -1;
            }
            int base = token.readerIndex();
            long issuedAtNanos = token.getLong(base);
            long ageNanos = System.nanoTime() - issuedAtNanos;
            if (ageNanos < 0L || ageNanos > TOKEN_TTL_NANOS) {
                return -1;
            }
            byte[] providedMac = new byte[MAC_LEN];
            token.getBytes(base + TIMESTAMP_LEN, providedMac);
            int odcidLen = total - HEADER_LEN;
            byte[] odcid = new byte[odcidLen];
            token.getBytes(base + HEADER_LEN, odcid);
            byte[] expectedMac = computeMac(issuedAtNanos, address.getAddress().getAddress(), odcid);
            return MessageDigest.isEqual(expectedMac, providedMac) ? HEADER_LEN : -1;
        }

        @Override
        public int maxTokenLength() {
            return MAX_TOKEN_LEN;
        }
    }

    private static QuicSslContext getClientSslContext() {
        QuicSslContext ctx = CLIENT_SSL_CONTEXT;
        if (ctx != null) {
            return ctx;
        }
        synchronized (KarmaQuicTransport.class) {
            if (CLIENT_SSL_CONTEXT == null) {
                QuicSslContextBuilder builder = QuicSslContextBuilder.forClient()
                    .applicationProtocols(ALPN_PROTOCOLS)
                    .earlyData(true);
                if (PIN_SHA256_BYTES != null) {
                    builder.trustManager(new PinningTrustManager(PIN_SHA256_BYTES));
                    LOGGER.info("KarmaNeoForge QUIC client enforcing TLS cert SPKI pin: {}", HEX.formatHex(PIN_SHA256_BYTES));
                } else {
                    builder.trustManager(InsecureTrustManagerFactory.INSTANCE);
                }
                CLIENT_SSL_CONTEXT = builder.build();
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
                        File certFile = new File(certPath);
                        SERVER_CERT_SPKI_SHA256 = spkiSha256FromCertFile(certFile);
                        SERVER_SSL_CONTEXT = QuicSslContextBuilder.forServer(new File(keyPath), null, certFile)
                            .applicationProtocols(ALPN_PROTOCOLS)
                            .earlyData(true)
                            .build();
                        LOGGER.info("KarmaNeoForge QUIC server using TLS cert: {} (SPKI sha256={})", certPath, SERVER_CERT_SPKI_SHA256);
                    } else {
                        ssc = new SelfSignedCertificate("karma-neoforge.local");
                        SERVER_CERT_SPKI_SHA256 = spkiSha256FromCertFile(ssc.certificate());
                        SERVER_SSL_CONTEXT = QuicSslContextBuilder.forServer(ssc.key(), null, ssc.cert())
                            .applicationProtocols(ALPN_PROTOCOLS)
                            .earlyData(true)
                            .build();
                        LOGGER.info("KarmaNeoForge QUIC server generated self-signed TLS 1.3 certificate (SPKI sha256={})", SERVER_CERT_SPKI_SHA256);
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
        LOGGER.info("Connecting via pure KarmaNeoForge QUIC/UDP ({}, {}, TLS 1.3, 0-RTT, cwnd={}, ALPN={}/{}) to {}",
            family, cc, INITIAL_CWND_PACKETS, ALPN_V2, ALPN_PROTOCOL, connectTarget);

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
            .initialMaxStreamsBidirectional(CLIENT_MAX_STREAMS_BIDI)
            .initialMaxStreamsUnidirectional(CLIENT_MAX_STREAMS_UNI)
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
                .streamHandler(clientBulkStreamInitializer())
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
                    final long streamTimeoutMs = Math.max(1000L, QUIC_CONNECT_TIMEOUT_MS);
                    final ScheduledFuture<?> streamTimeout = quicChannel.eventLoop().schedule(() -> {
                        if (decided.compareAndSet(false, true)) {
                            quicChannel.close().addListener(qcf -> udpChannel.close());
                            connectPromise.tryFailure(new TimeoutException("Timed out opening QUIC main stream after " + streamTimeoutMs + " ms"));
                        }
                    }, streamTimeoutMs, TimeUnit.MILLISECONDS);
                    quicChannel.closeFuture().addListener(qcf -> {
                        streamTimeout.cancel(false);
                        if (decided.compareAndSet(false, true)) {
                            connectPromise.tryFailure(new ClosedChannelException());
                        }
                        udpChannel.close();
                    });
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
                                    streamTimeout.cancel(false);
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
                            streamTimeout.cancel(false);
                            if (decided.compareAndSet(false, true)) {
                                connectPromise.tryFailure(sf.cause());
                            }
                            quicChannel.close().addListener(qcf -> udpChannel.close());
                            return;
                        }
                        QuicStreamChannel stream = (QuicStreamChannel) sf.getNow();
                        if (connectPromise.isCancelled() || decided.get() && !connectPromise.isSuccess()) {
                            streamTimeout.cancel(false);
                            stream.close();
                            quicChannel.close().addListener(qcf -> udpChannel.close());
                            return;
                        }
                        stream.closeFuture().addListener(cf -> {
                            streamTimeout.cancel(false);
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
            ? Math.max(1, Math.min(QUIC_THREADS, mt.executorCount()))
            : 1;
        QuicCongestionControlAlgorithm cc = congestionAlgorithm();
        LOGGER.info("Starting pure KarmaNeoForge QUIC/UDP server ({}, {}, sockets={}, TLS 1.3, 0-RTT, cwnd={}, ALPN={}/{}) on {}:{}",
            family, cc, socketCount, INITIAL_CWND_PACKETS, ALPN_V2, ALPN_PROTOCOL, bindAddress, port);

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
                    .initialMaxStreamsBidirectional(SERVER_MAX_STREAMS_BIDI)
                    .initialMaxStreamsUnidirectional(SERVER_MAX_STREAMS_UNI)
                    .maxRecvUdpPayloadSize(MAX_RECV_UDP_PAYLOAD)
                    .maxSendUdpPayloadSize(MAX_SEND_UDP_PAYLOAD)
                    .discoverPmtu(DISCOVER_PMTU)
                    .grease(false)
                    .flushStrategy(flushStrategy())
                    // Multi-socket SO_REUSEPORT routes by 4-tuple, so only enable active migration on single-socket binds.
                    .activeMigration(socketCount == 1)
                    .tokenHandler(SERVER_TOKEN_HANDLER)
                    .handler(new ChannelInitializer<QuicChannel>() {
                        @Override
                        protected void initChannel(QuicChannel qc) {
                            ACTIVE_SERVER_QUIC_CHANNELS.add(qc);
                            qc.closeFuture().addListener(cf -> ACTIVE_SERVER_QUIC_CHANNELS.remove(qc));
                        }
                    })
                    .streamHandler(new ChannelInitializer<QuicStreamChannel>() {
                        @Override
                        protected void initChannel(QuicStreamChannel ch) {
                            if (ch.type() != QuicStreamType.BIDIRECTIONAL) {
                                ch.close();
                                return;
                            }
                            QuicChannel parent = ch.parent();
                            if (parent == null) {
                                ch.close();
                                return;
                            }
                            AtomicBoolean hasMain = parent.attr(SERVER_MAIN_STREAM_ATTR).get();
                            if (hasMain == null) {
                                hasMain = new AtomicBoolean(false);
                                AtomicBoolean existing = parent.attr(SERVER_MAIN_STREAM_ATTR).setIfAbsent(hasMain);
                                if (existing != null) {
                                    hasMain = existing;
                                }
                            }
                            if (!hasMain.compareAndSet(false, true)) {
                                LOGGER.warn("Rejecting extra bidirectional QUIC stream {} from {}", ch.streamId(), parent.remoteSocketAddress());
                                ch.close();
                                return;
                            }
                            ch.closeFuture().addListener(cf -> {
                                if (parent.isActive()) {
                                    parent.flush();
                                    parent.close();
                                }
                            });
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
