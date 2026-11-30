package diffluence.loadgen;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.ByteToMessageDecoder;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ClientboundPingPacket;
import net.minecraft.network.protocol.common.ServerboundClientInformationPacket;
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.network.protocol.configuration.ClientboundSelectKnownPacks;
import net.minecraft.network.protocol.configuration.ConfigurationProtocols;
import net.minecraft.network.protocol.configuration.ServerboundFinishConfigurationPacket;
import net.minecraft.network.protocol.configuration.ServerboundSelectKnownPacks;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundSetHealthPacket;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundChunkBatchReceivedPacket;
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket;
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
import net.minecraft.network.protocol.game.ServerboundConfigurationAcknowledgedPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.network.protocol.handshake.ClientIntent;
import net.minecraft.network.protocol.handshake.ClientIntentionPacket;
import net.minecraft.network.protocol.handshake.HandshakeProtocols;
import net.minecraft.network.protocol.login.LoginProtocols;
import net.minecraft.network.protocol.login.ServerboundCustomQueryAnswerPacket;
import net.minecraft.network.protocol.login.ServerboundHelloPacket;
import net.minecraft.network.protocol.login.ServerboundLoginAcknowledgedPacket;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ParticleStatus;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.entity.player.ChatVisiblity;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Headless protocol-level Minecraft bot swarm for realistic server load.
 *
 * <p>Uses the server jar's own packet codecs (same protocol as the server under test) but no
 * client game code. Bots walk on terrain decoded from chunk heightmaps with vanilla-like
 * gravity/step limits, so the server's movement validation is exercised normally.
 *
 * <p>Roles (by name prefix, also read by the bench plugin for placement):
 * t = town wanderer, a = AFK, e = explorer (orbits the center), b = base dweller.
 */
public final class LoadGen {
    static final double WALK = 0.21585;   // 4.317 m/s
    static final double SPRINT = 0.2806;  // 5.612 m/s
    static final int MIN_Y = -64;

    static Map<String, Integer> CB_LOGIN, CB_CONFIG, CB_GAME;
    static String[] CB_LOGIN_N, CB_CONFIG_N, CB_GAME_N;
    static StreamCodec<ByteBuf, Packet<?>> SB_HANDSHAKE, SB_LOGIN, SB_CONFIG, SB_GAME;

    static final AtomicLong statTeleports = new AtomicLong(), statChunks = new AtomicLong(),
            statDeaths = new AtomicLong(), statBytes = new AtomicLong(), statMoves = new AtomicLong(),
            statBlocked = new AtomicLong();
    static final Map<String, Integer> disconnectReasons = new ConcurrentHashMap<>();
    static final List<Bot> bots = new ArrayList<>();
    static PrintStream log = System.out;

    public static void main(String[] args) throws Exception {
        Map<String, String> a = parseArgs(args);
        String host = a.getOrDefault("host", "127.0.0.1");
        int port = Integer.parseInt(a.getOrDefault("port", "25565"));
        String spec = a.getOrDefault("roles", "t:10");
        long seed = Long.parseLong(a.getOrDefault("seed", "1"));
        int vd = Integer.parseInt(a.getOrDefault("vd", "12"));
        int joinMs = Integer.parseInt(a.getOrDefault("join-ms", "200"));
        int threads = Integer.parseInt(a.getOrDefault("threads", "4"));
        String[] c = a.getOrDefault("center", "0,0").split(",");
        double cx = Double.parseDouble(c[0]), cz = Double.parseDouble(c[1]);
        double townR = Double.parseDouble(a.getOrDefault("town-r", "56"));
        float chunksPerTick = Float.parseFloat(a.getOrDefault("chunks-per-tick", "32"));
        Path statusFile = a.containsKey("status") ? Path.of(a.get("status")) : null;

        SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        initProtocols();

        EventLoopGroup group = new MultiThreadIoEventLoopGroup(threads, NioIoHandler.newFactory());
        SplittableRandom rnd = new SplittableRandom(seed);
        List<String[]> plan = new ArrayList<>();
        for (String part : spec.split(",")) {
            String[] kv = part.split(":");
            int n = Integer.parseInt(kv[1]);
            for (int i = 0; i < n; i++) {
                plan.add(new String[]{kv[0], String.format("%s%03d", kv[0], i)});
            }
        }
        log.printf("loadgen: %d bots -> %s:%d vd=%d roles=%s%n", plan.size(), host, port, vd, spec);
        for (String[] p : plan) {
            Bot bot = new Bot(p[1], p[0].charAt(0), rnd.split(), vd, cx, cz, townR, chunksPerTick);
            bots.add(bot);
            bot.connect(group, host, port);
            Thread.sleep(joinMs);
        }
        long start = System.nanoTime();
        while (true) {
            Thread.sleep(10_000);
            int play = 0, dead = 0;
            for (Bot b : bots) {
                if (b.state == State.PLAY && b.positioned) play++;
                if (b.closed) dead++;
            }
            String line = String.format("loadgen t=%ds play=%d closed=%d tp=%d chunks=%d moves=%d blocked=%d deaths=%d rxMB=%.1f disc=%s",
                    (System.nanoTime() - start) / 1_000_000_000L, play, dead, statTeleports.get(), statChunks.get(),
                    statMoves.get(), statBlocked.get(), statDeaths.get(), statBytes.get() / 1e6, disconnectReasons);
            log.println(line);
            if (statusFile != null) {
                Files.writeString(statusFile, "play=" + play + "\nclosed=" + dead + "\ntotal=" + bots.size() + "\n");
            }
        }
    }

    static Map<String, String> parseArgs(String[] args) {
        Map<String, String> m = new HashMap<>();
        for (String s : args) {
            if (s.startsWith("--")) {
                int eq = s.indexOf('=');
                if (eq > 0) m.put(s.substring(2, eq), s.substring(eq + 1));
                else m.put(s.substring(2), "true");
            }
        }
        return m;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    static void initProtocols() {
        CB_LOGIN = new HashMap<>(); CB_CONFIG = new HashMap<>(); CB_GAME = new HashMap<>();
        CB_LOGIN_N = names(LoginProtocols.CLIENTBOUND_TEMPLATE.details(), CB_LOGIN);
        CB_CONFIG_N = names(ConfigurationProtocols.CLIENTBOUND_TEMPLATE.details(), CB_CONFIG);
        CB_GAME_N = names(GameProtocols.CLIENTBOUND_TEMPLATE.details(), CB_GAME);
        SB_HANDSHAKE = (StreamCodec) HandshakeProtocols.SERVERBOUND.codec();
        SB_LOGIN = (StreamCodec) LoginProtocols.SERVERBOUND.codec();
        SB_CONFIG = (StreamCodec) ConfigurationProtocols.SERVERBOUND.codec();
        ProtocolInfo<?> game = GameProtocols.SERVERBOUND_TEMPLATE.bind(
                RegistryFriendlyByteBuf.decorator(RegistryAccess.EMPTY), new GameProtocols.Context() {
                    @Override public boolean hasInfiniteMaterials() { return false; }
                    @Override public boolean canUseCommandBlocks() { return false; }
                });
        SB_GAME = (StreamCodec) game.codec();
    }

    static String[] names(ProtocolInfo.Details d, Map<String, Integer> out) {
        String[] arr = new String[256];
        d.listPackets((type, id) -> {
            String n = type.id().getPath();
            out.put(n, id);
            if (id < arr.length) arr[id] = n;
        });
        return arr;
    }

    enum State { LOGIN, CONFIG, PLAY }

    static final class Bot {
        final String name;
        final char role;
        final SplittableRandom rnd;
        final int vd;
        final double cx, cz, townR;
        final float chunksPerTick;
        volatile State state = State.LOGIN;
        volatile boolean closed;
        volatile boolean positioned;
        Channel ch;
        int threshold = -1;
        final Inflater inflater = new Inflater();
        // physics state (event-loop confined)
        double x, y, z, vy;
        float yaw, pitch;
        boolean onGround = true;
        boolean loadedSent;
        double anchorX, anchorZ, goalX, goalZ;
        int idleTicks, ticksSinceSend, tick;
        double orbitR, orbitDir;
        final Map<Long, short[]> heights = new HashMap<>();

        Bot(String name, char role, SplittableRandom rnd, int vd, double cx, double cz, double townR, float cpt) {
            this.name = name; this.role = role; this.rnd = rnd; this.vd = vd;
            this.cx = cx; this.cz = cz; this.townR = townR; this.chunksPerTick = cpt;
            this.orbitDir = rnd.nextBoolean() ? 1 : -1;
        }

        void connect(EventLoopGroup group, String host, int port) {
            io.netty.bootstrap.Bootstrap b = new io.netty.bootstrap.Bootstrap();
            b.group(group).channel(NioSocketChannel.class)
                    .option(ChannelOption.TCP_NODELAY, true)
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel c) {
                            c.pipeline().addLast(new Framer(Bot.this));
                        }
                    });
            ChannelFuture f = b.connect(host, port);
            f.addListener(fut -> {
                if (!fut.isSuccess()) {
                    log.println(name + " connect failed: " + fut.cause());
                    closed = true;
                    return;
                }
                ch = f.channel();
                ch.closeFuture().addListener(x -> {
                    if (!closed) {
                        closed = true;
                        disconnectReasons.merge("closed", 1, Integer::sum);
                    }
                });
                send(SB_HANDSHAKE, new ClientIntentionPacket(SharedConstants.getProtocolVersion(), host, port, ClientIntent.LOGIN));
                send(SB_LOGIN, new ServerboundHelloPacket(name, UUIDUtil.createOfflinePlayerUUID(name)));
                ch.eventLoop().scheduleAtFixedRate(this::clientTick, 50 + rnd.nextInt(50), 50, TimeUnit.MILLISECONDS);
            });
        }

        void send(StreamCodec<ByteBuf, Packet<?>> codec, Packet<?> p) {
            if (ch == null || !ch.isActive()) return;
            ByteBuf body = Unpooled.buffer(64);
            codec.encode(body, p);
            ByteBuf out = Unpooled.buffer(body.readableBytes() + 8);
            if (threshold >= 0) {
                writeVarInt(out, body.readableBytes() + 1);
                writeVarInt(out, 0); // uncompressed
            } else {
                writeVarInt(out, body.readableBytes());
            }
            out.writeBytes(body);
            body.release();
            ch.writeAndFlush(out);
        }

        void onPacket(ByteBuf buf) {
            FriendlyByteBuf fb = new FriendlyByteBuf(buf);
            int id = fb.readVarInt();
            switch (state) {
                case LOGIN -> onLogin(id, fb);
                case CONFIG -> onConfig(id, fb);
                case PLAY -> onPlay(id, fb);
            }
        }

        void onLogin(int id, FriendlyByteBuf fb) {
            String n = CB_LOGIN_N[id];
            switch (n) {
                case "login_compression" -> threshold = fb.readVarInt();
                case "login_finished" -> {
                    send(SB_LOGIN, ServerboundLoginAcknowledgedPacket.INSTANCE);
                    state = State.CONFIG;
                    send(SB_CONFIG, new ServerboundClientInformationPacket(new ClientInformation(
                            "en_us", vd, ChatVisiblity.FULL, true, 0x7f, HumanoidArm.RIGHT, false, true, ParticleStatus.ALL)));
                }
                case "custom_query" -> send(SB_LOGIN, new ServerboundCustomQueryAnswerPacket(fb.readVarInt(), null));
                case "login_disconnect" -> disconnect("login:" + fb.readUtf());
                case "hello" -> disconnect("login:online-mode");
                default -> { }
            }
        }

        void onConfig(int id, FriendlyByteBuf fb) {
            String n = CB_CONFIG_N[id];
            switch (n) {
                case "select_known_packs" -> {
                    ClientboundSelectKnownPacks p = ClientboundSelectKnownPacks.STREAM_CODEC.decode(fb);
                    send(SB_CONFIG, new ServerboundSelectKnownPacks(p.knownPacks()));
                }
                case "finish_configuration" -> {
                    send(SB_CONFIG, ServerboundFinishConfigurationPacket.INSTANCE);
                    state = State.PLAY;
                }
                case "keep_alive" -> send(SB_CONFIG, new ServerboundKeepAlivePacket(ClientboundKeepAlivePacket.STREAM_CODEC.decode(fb).getId()));
                case "ping" -> send(SB_CONFIG, new ServerboundPongPacket(ClientboundPingPacket.STREAM_CODEC.decode(fb).getId()));
                case "disconnect" -> disconnect("config");
                default -> { }
            }
        }

        void onPlay(int id, FriendlyByteBuf fb) {
            String n = CB_GAME_N[id];
            if (n == null) return;
            switch (n) {
                case "keep_alive" -> send(SB_GAME, new ServerboundKeepAlivePacket(ClientboundKeepAlivePacket.STREAM_CODEC.decode(fb).getId()));
                case "ping" -> send(SB_GAME, new ServerboundPongPacket(ClientboundPingPacket.STREAM_CODEC.decode(fb).getId()));
                case "player_position" -> onTeleport(ClientboundPlayerPositionPacket.STREAM_CODEC.decode(fb));
                case "chunk_batch_finished" -> send(SB_GAME, new ServerboundChunkBatchReceivedPacket(chunksPerTick));
                case "level_chunk_with_light" -> onChunk(fb);
                case "forget_level_chunk" -> {
                    long packed = fb.readLong(); // ChunkPos packed long
                    heights.remove(packed);
                }
                case "set_health" -> {
                    ClientboundSetHealthPacket p = ClientboundSetHealthPacket.STREAM_CODEC.decode(fb);
                    if (p.getHealth() <= 0f) {
                        statDeaths.incrementAndGet();
                        send(SB_GAME, new ServerboundClientCommandPacket(ServerboundClientCommandPacket.Action.PERFORM_RESPAWN));
                        positioned = false;
                    }
                }
                case "start_configuration" -> {
                    send(SB_GAME, ServerboundConfigurationAcknowledgedPacket.INSTANCE);
                    state = State.CONFIG;
                    positioned = false;
                }
                case "respawn" -> positioned = false;
                case "disconnect" -> disconnect("play");
                default -> { }
            }
        }

        void disconnect(String why) {
            disconnectReasons.merge(why, 1, Integer::sum);
            closed = true;
            if (ch != null) ch.close();
        }

        void onTeleport(ClientboundPlayerPositionPacket p) {
            statTeleports.incrementAndGet();
            PositionMoveRotation cur = new PositionMoveRotation(new Vec3(x, y, z), Vec3.ZERO, yaw, pitch);
            PositionMoveRotation abs = PositionMoveRotation.calculateAbsolute(cur, p.change(), p.relatives());
            double nx = abs.position().x, ny = abs.position().y, nz = abs.position().z;
            boolean far = !positioned || Math.abs(nx - x) + Math.abs(nz - z) > 16;
            x = nx; y = ny; z = nz; yaw = abs.yRot(); pitch = 0;
            vy = 0;
            onGround = true;
            // 26.3: the accept packet carries the client pose (no separate move packet), and the server allows
            // at most one position packet per client tick (reset by ServerboundClientTickEndPacket)
            send(SB_GAME, new ServerboundAcceptTeleportationPacket(p.id(), x, y, z, yaw, pitch));
            ticksSinceSend = 0;
            if (far) {
                anchorX = x; anchorZ = z;
                goalX = x; goalZ = z;
                if (role == 'e') {
                    orbitR = Math.max(32, Math.hypot(x - cx, z - cz));
                }
            } else {
                // correction: choose a new goal
                pickGoal();
            }
            positioned = true;
            if (!loadedSent) {
                send(SB_GAME, new ServerboundPlayerLoadedPacket());
                loadedSent = true;
            }
        }

        void onChunk(FriendlyByteBuf fb) {
            statChunks.incrementAndGet();
            int chx = fb.readInt();
            int chz = fb.readInt();
            int maps = fb.readVarInt();
            short[] col = null;
            for (int i = 0; i < maps; i++) {
                Heightmap.Types t = Heightmap.Types.STREAM_CODEC.decode(fb);
                int len = fb.readVarInt();
                long[] data = new long[len];
                for (int j = 0; j < len; j++) data[j] = fb.readLong();
                if (t == Heightmap.Types.MOTION_BLOCKING && len > 0) {
                    int bits = 9; // 384-tall world: ceil(log2(385)) = 9
                    int perLong = 64 / bits;
                    col = new short[256];
                    long mask = (1L << bits) - 1;
                    for (int k = 0; k < 256; k++) {
                        long w = data[k / perLong];
                        col[k] = (short) ((w >>> ((k % perLong) * bits)) & mask);
                    }
                }
            }
            if (col != null) {
                heights.put(((long) chz << 32) | (chx & 0xffffffffL), col);
            }
            fb.skipBytes(fb.readableBytes());
        }

        /** Top of the motion-blocking column at block (bx,bz), or Integer.MIN_VALUE if unknown. */
        int top(int bx, int bz) {
            short[] col = heights.get(((long) (bz >> 4) << 32) | ((bx >> 4) & 0xffffffffL));
            if (col == null) return Integer.MIN_VALUE;
            return MIN_Y + col[(bx & 15) + ((bz & 15) << 4)];
        }

        /** Standing height for a 0.6-wide player box centred at (px,pz). */
        double ground(double px, double pz) {
            int m = Integer.MIN_VALUE;
            for (int dx = -1; dx <= 1; dx += 2) {
                for (int dz = -1; dz <= 1; dz += 2) {
                    int t = top((int) Math.floor(px + dx * 0.299), (int) Math.floor(pz + dz * 0.299));
                    if (t == Integer.MIN_VALUE) return Double.NaN;
                    m = Math.max(m, t);
                }
            }
            return m;
        }

        void pickGoal() {
            switch (role) {
                case 't' -> { goalX = cx + (rnd.nextDouble() * 2 - 1) * townR; goalZ = cz + (rnd.nextDouble() * 2 - 1) * townR; }
                case 'b', 's' -> { goalX = anchorX + (rnd.nextDouble() * 2 - 1) * 20; goalZ = anchorZ + (rnd.nextDouble() * 2 - 1) * 20; }
                case 'e' -> orbitR += (rnd.nextDouble() * 2 - 1) * 6;
                default -> { goalX = x; goalZ = z; }
            }
            idleTicks = role == 'e' ? 0 : rnd.nextInt(60);
        }

        void clientTick() {
            if (closed || state != State.PLAY || !positioned) return;
            tick++;
            boolean moved = false;
            if (role != 'a') {
                moved = stepMovement();
            }
            ticksSinceSend++;
            if (moved || !onGround) {
                send(SB_GAME, new ServerboundMovePlayerPacket.PosRot(x, y, z, yaw, pitch, onGround, false));
                ticksSinceSend = 0;
                statMoves.incrementAndGet();
            } else if (ticksSinceSend >= 20) {
                send(SB_GAME, new ServerboundMovePlayerPacket.Pos(x, y, z, onGround, false));
                ticksSinceSend = 0;
            }
            send(SB_GAME, ServerboundClientTickEndPacket.INSTANCE);
        }

        boolean stepMovement() {
            double dirX, dirZ, speed;
            if (role == 'e') {
                double ang = Math.atan2(z - cz, x - cx);
                double r = Math.hypot(x - cx, z - cz);
                // tangent plus radial correction toward the orbit radius
                double tx = -Math.sin(ang) * orbitDir, tz = Math.cos(ang) * orbitDir;
                double rc = Math.max(-0.5, Math.min(0.5, (orbitR - r) / 16.0));
                dirX = tx + Math.cos(ang) * rc;
                dirZ = tz + Math.sin(ang) * rc;
                speed = SPRINT;
            } else {
                if (idleTicks > 0 && onGround) { idleTicks--; return false; }
                dirX = goalX - x; dirZ = goalZ - z;
                double d = Math.hypot(dirX, dirZ);
                if (d < 0.5) { pickGoal(); return false; }
                speed = WALK;
            }
            double len = Math.hypot(dirX, dirZ);
            if (len < 1e-6) return false;
            dirX /= len; dirZ /= len;
            double nx = x + dirX * speed, nz = z + dirZ * speed;
            double g = ground(nx, nz);
            if (Double.isNaN(g)) return false; // chunk not received yet
            yaw = (float) Math.toDegrees(Math.atan2(-dirX, dirZ));
            if (onGround) {
                if (g > y + 1.2) { // wall: can't step or jump it
                    statBlocked.incrementAndGet();
                    if (role == 'e') { orbitR += 12 * (rnd.nextBoolean() ? 1 : -1); orbitDir = -orbitDir; }
                    else pickGoal();
                    return false;
                }
                x = nx; z = nz;
                if (g >= y) {
                    y = g; // step / jump up
                } else {
                    onGround = false; vy = 0;
                    fall(g);
                }
            } else {
                x = nx; z = nz;
                fall(g);
            }
            return true;
        }

        void fall(double g) {
            vy = (vy - 0.08) * 0.98;
            y += vy;
            if (y <= g) { y = g; vy = 0; onGround = true; }
        }
    }

    static void writeVarInt(ByteBuf b, int v) {
        while ((v & ~0x7F) != 0) {
            b.writeByte((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        b.writeByte(v);
    }

    /** Length-prefixed framing + optional zlib decompression; dispatches whole packets to the bot. */
    static final class Framer extends ByteToMessageDecoder {
        final Bot bot;
        Framer(Bot bot) { this.bot = bot; }

        @Override
        protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
            while (true) {
                in.markReaderIndex();
                int len = 0, shift = 0;
                boolean complete = false;
                while (in.isReadable()) {
                    byte bt = in.readByte();
                    len |= (bt & 0x7F) << shift;
                    shift += 7;
                    if ((bt & 0x80) == 0) { complete = true; break; }
                    if (shift > 21) throw new IllegalStateException("varint too long");
                }
                if (!complete || in.readableBytes() < len) { in.resetReaderIndex(); return; }
                ByteBuf frame = in.readSlice(len);
                statBytes.addAndGet(len);
                ByteBuf payload = frame;
                ByteBuf inflated = null;
                if (bot.threshold >= 0) {
                    int dataLen = new FriendlyByteBuf(frame).readVarInt();
                    if (dataLen != 0) {
                        byte[] src = new byte[frame.readableBytes()];
                        frame.readBytes(src);
                        byte[] dst = new byte[dataLen];
                        bot.inflater.setInput(src);
                        try {
                            int got = 0;
                            while (got < dataLen) {
                                int r = bot.inflater.inflate(dst, got, dataLen - got);
                                if (r == 0 && (bot.inflater.finished() || bot.inflater.needsInput())) break;
                                got += r;
                            }
                        } catch (DataFormatException e) {
                            throw new IllegalStateException(e);
                        } finally {
                            bot.inflater.reset();
                        }
                        inflated = Unpooled.wrappedBuffer(dst);
                        payload = inflated;
                    }
                }
                try {
                    bot.onPacket(payload);
                } catch (Exception e) {
                    disconnectReasons.merge("ex:" + e.getClass().getSimpleName(), 1, Integer::sum);
                } finally {
                    if (inflated != null) inflated.release();
                }
            }
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            disconnectReasons.merge("netex:" + cause.getClass().getSimpleName(), 1, Integer::sum);
            ctx.close();
        }
    }
}
