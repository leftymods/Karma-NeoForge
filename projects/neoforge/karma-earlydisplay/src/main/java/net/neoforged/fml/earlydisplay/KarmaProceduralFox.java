package net.neoforged.fml.earlydisplay;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL32C;
import org.lwjgl.stb.STBImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

/**
 * Pure Java + OpenGL 3.2 Core real-time procedural 3D Minecraft Fox renderer
 * for KarmaNeoForge's EarlyDisplay loading screen.
 *
 * Replaces static 256x3584 sprite sheets with:
 * - Exact 10-cube Minecraft fox geometry (48x32 vanilla UV)
 * - 10 seamless organic animations (sleep, idle, walk, run, running_in_circles,
 *   sniff, sitting, shake, happy, break_dance)
 * - 11 curated skins (classic red/snow, 4 varied-foxes, 5 procedural coats)
 * - Automatic no-repeat randomization of both skin & animation per launch
 * - Natural irregular double-blinking in real time on every awake skin
 * - Crisp OpenGL nearest-neighbor pixels + soft directional shading
 *
 * System properties:
 *   -Dkarma.fox.coat=<id|random>    (default: random)
 *   -Dkarma.fox.anim=<id|random>    (default: random)
 *   -Dkarma.fox.blink=true|false    (default: true)
 */
public final class KarmaProceduralFox {
    private static final float S = 1.0f / 16.0f;
    private static final float PI = (float) Math.PI;
    private static final float TAU = (float) (Math.PI * 2.0);
    private static final Random RNG = new Random();

    private static final String[] ANIMS = {
        "sleep", "idle", "walk", "run", "running_in_circles",
        "sniff", "sitting", "shake", "happy", "break_dance"
    };

    private static final String[] COAT_IDS = {
        "red", "snow", "vf_fox2", "vf_fox12", "vf_snow4", "vf_snow5",
        "silver", "cross", "fennec", "sakura", "spirit"
    };

    // { furR, furG, furB, darkR, darkG, darkB, tipR, tipG, tipB }
    private static int[] paletteFor(String coat) {
        return switch (coat) {
            case "snow"   -> new int[] { 222, 232, 240,  42,  54,  64, 250, 253, 255 };
            case "silver" -> new int[] {  54,  56,  66,  22,  24,  28, 218, 222, 235 };
            case "cross"  -> new int[] { 168,  88,  36,  36,  26,  22, 242, 236, 225 };
            case "fennec" -> new int[] { 228, 194, 138, 145, 112,  74, 252, 246, 232 };
            case "sakura" -> new int[] { 240, 162, 184, 142,  74,  96, 255, 245, 248 };
            case "spirit" -> new int[] { 110, 206, 232,  34,  82, 112, 236, 252, 255 };
            default       -> null;
        };
    }

    private static final String VERT_SRC =
        "#version 150 core\n" +
        "in vec3 aPos;\n" +
        "in vec3 aNrm;\n" +
        "in vec2 aUv;\n" +
        "uniform mat4 uMvp;\n" +
        "uniform mat3 uNrmMat;\n" +
        "out vec2 vUv;\n" +
        "out vec3 vNrm;\n" +
        "void main() {\n" +
        "  vUv = aUv;\n" +
        "  vNrm = normalize(uNrmMat * aNrm);\n" +
        "  gl_Position = uMvp * vec4(aPos, 1.0);\n" +
        "}\n";

    private static final String FRAG_SRC =
        "#version 150 core\n" +
        "in vec2 vUv;\n" +
        "in vec3 vNrm;\n" +
        "uniform sampler2D uTex;\n" +
        "out vec4 oColor;\n" +
        "void main() {\n" +
        "  vec4 c = texture(uTex, vUv);\n" +
        "  if (c.a < 0.1) discard;\n" +
        "  vec3 L = normalize(vec3(-0.45, 0.80, -0.60));\n" +
        "  float diff = max(dot(normalize(vNrm), L), 0.0);\n" +
        "  float shade = 0.62 + 0.38 * diff;\n" +
        "  if (vNrm.y < -0.5) shade *= 0.82;\n" +
        "  oColor = vec4(c.rgb * shade, c.a);\n" +
        "}\n";

    private static final class CubePart {
        final int vao, vbo, ebo, indexCount;
        final float[] localMat = new float[16];
        final float[] worldMat = new float[16];
        float px, py, pz;
        float rx, ry, rz;
        float sx = 1f, sy = 1f, sz = 1f;
        boolean visible = true;
        CubePart parent;

        CubePart(float[] from, float[] to, float[] pivot, int[][] uvs, boolean preRotateBody) {
            float x0 = (from[0] - pivot[0]) * S, y0 = (from[1] - pivot[1]) * S, z0 = (from[2] - pivot[2]) * S;
            float x1 = (to[0]   - pivot[0]) * S, y1 = (to[1]   - pivot[1]) * S, z1 = (to[2]   - pivot[2]) * S;

            float[] verts = new float[24 * 8];
            int[] indices = new int[36];
            int[] vo = {0}, io = {0}, bi = {0};

            // 6 faces matching Fox Sprite Studio exact UV mapping (48x32)
            addFace(verts, indices, vo, io, bi, x1,y1,z0, x0,y1,z0, x0,y0,z0, x1,y0,z0,  0, 0,-1, uvs[0]); // north
            addFace(verts, indices, vo, io, bi, x0,y1,z1, x1,y1,z1, x1,y0,z1, x0,y0,z1,  0, 0, 1, uvs[1]); // south
            addFace(verts, indices, vo, io, bi, x1,y1,z1, x1,y1,z0, x1,y0,z0, x1,y0,z1,  1, 0, 0, uvs[2]); // east
            addFace(verts, indices, vo, io, bi, x0,y1,z0, x0,y1,z1, x0,y0,z1, x0,y0,z0, -1, 0, 0, uvs[3]); // west
            addFace(verts, indices, vo, io, bi, x0,y1,z0, x1,y1,z0, x1,y1,z1, x0,y1,z1,  0, 1, 0, uvs[4]); // up
            addFace(verts, indices, vo, io, bi, x0,y0,z1, x1,y0,z1, x1,y0,z0, x0,y0,z0,  0,-1, 0, uvs[5]); // down

            if (preRotateBody) {
                // Rotate vertices & normals -90° around X (y' = z, z' = -y)
                for (int i = 0; i < 24; i++) {
                    int b = i * 8;
                    float y = verts[b + 1], z = verts[b + 2];
                    verts[b + 1] = z;
                    verts[b + 2] = -y;
                    float ny = verts[b + 4], nz = verts[b + 5];
                    verts[b + 4] = nz;
                    verts[b + 5] = -ny;
                }
            }

            indexCount = 36;
            vao = GL32C.glGenVertexArrays();
            vbo = GL32C.glGenBuffers();
            ebo = GL32C.glGenBuffers();
            GL32C.glBindVertexArray(vao);
            GL32C.glBindBuffer(GL32C.GL_ARRAY_BUFFER, vbo);
            FloatBuffer fb = BufferUtils.createFloatBuffer(verts.length).put(verts).flip();
            GL32C.glBufferData(GL32C.GL_ARRAY_BUFFER, fb, GL32C.GL_STATIC_DRAW);
            GL32C.glBindBuffer(GL32C.GL_ELEMENT_ARRAY_BUFFER, ebo);
            IntBuffer ib = BufferUtils.createIntBuffer(indices.length).put(indices).flip();
            GL32C.glBufferData(GL32C.GL_ELEMENT_ARRAY_BUFFER, ib, GL32C.GL_STATIC_DRAW);
            int stride = 8 * 4;
            GL32C.glEnableVertexAttribArray(0);
            GL32C.glVertexAttribPointer(0, 3, GL32C.GL_FLOAT, false, stride, 0L);
            GL32C.glEnableVertexAttribArray(1);
            GL32C.glVertexAttribPointer(1, 3, GL32C.GL_FLOAT, false, stride, 12L);
            GL32C.glEnableVertexAttribArray(2);
            GL32C.glVertexAttribPointer(2, 2, GL32C.GL_FLOAT, false, stride, 24L);
            GL32C.glBindVertexArray(0);
        }

        private static void addFace(float[] v, int[] idx, int[] vo, int[] io, int[] bi,
                                    float tlx, float tly, float tlz,
                                    float trx, float try_, float trz,
                                    float brx, float bry, float brz,
                                    float blx, float bly, float blz,
                                    float nx, float ny, float nz, int[] uv) {
            float u1 = uv[0] / 48.0f, v1 = uv[1] / 32.0f, u2 = uv[2] / 48.0f, v2 = uv[3] / 32.0f;
            int b = bi[0]; bi[0] += 4;
            putV(v, vo, tlx, tly, tlz, nx, ny, nz, u1, v1);
            putV(v, vo, blx, bly, blz, nx, ny, nz, u1, v2);
            putV(v, vo, brx, bry, brz, nx, ny, nz, u2, v2);
            putV(v, vo, trx, try_, trz, nx, ny, nz, u2, v1);
            int o = io[0];
            idx[o] = b; idx[o + 1] = b + 1; idx[o + 2] = b + 2;
            idx[o + 3] = b; idx[o + 4] = b + 2; idx[o + 5] = b + 3;
            io[0] = o + 6;
        }

        private static void putV(float[] v, int[] vo, float x, float y, float z, float nx, float ny, float nz, float u, float vt) {
            int o = vo[0];
            v[o] = x; v[o + 1] = y; v[o + 2] = z;
            v[o + 3] = nx; v[o + 4] = ny; v[o + 5] = nz;
            v[o + 6] = u; v[o + 7] = vt;
            vo[0] = o + 8;
        }
    }

    private static final class GroupNode {
        final float[] localMat = new float[16];
        final float[] worldMat = new float[16];
        float px, py, pz, rx, ry, rz, sx = 1f, sy = 1f, sz = 1f;
        boolean visible = true;
        GroupNode parent;

        void reset() {
            px = py = pz = rx = ry = rz = 0f;
            sx = sy = sz = 1f;
            visible = true;
        }

        void update() {
            composeYXZ(localMat, px, py, pz, rx, ry, rz, sx, sy, sz);
            if (parent != null) {
                mulMat4(worldMat, parent.worldMat, localMat);
            } else {
                System.arraycopy(localMat, 0, worldMat, 0, 16);
            }
        }
    }

    // ---- Instance state (one per EarlyDisplay window) ----
    private static final String QUAD_VERT_SRC =
        "#version 150 core\n" +
        "in vec2 aPos;\n" +
        "in vec2 aUv;\n" +
        "uniform vec4 uRect;\n" + // (x0, y0, x1, y1) in NDC
        "out vec2 vUv;\n" +
        "void main() {\n" +
        "  vUv = aUv;\n" +
        "  vec2 p = mix(uRect.xy, uRect.zw, aPos);\n" +
        "  gl_Position = vec4(p, 0.0, 1.0);\n" +
        "}\n";

    private static final String QUAD_FRAG_SRC =
        "#version 150 core\n" +
        "in vec2 vUv;\n" +
        "uniform sampler2D uTex;\n" +
        "uniform float uAlpha;\n" +
        "out vec4 oColor;\n" +
        "void main() {\n" +
        "  vec4 c = texture(uTex, vUv);\n" +
        "  c.a *= uAlpha;\n" +
        "  if (c.a < 0.02) discard;\n" +
        "  oColor = c;\n" +
        "}\n";

    private static final int FBO_SIZE = Math.max(32, Math.min(512, Integer.getInteger("karma.fox.res", 128)));
    private int fbo, fboTex, fboDepth, zTex;
    private int quadProg, quadVao, quadVbo, uRect, uQuadTex, uQuadAlpha;

    private int program, uMvp, uNrmMat, uTex;
    private int texAwake, texSleep;
    private final String animId;
    private final String coatId;
    private final boolean blinkEnabled;
    private long startNanos;
    private long lastNanos;
    private float blinkTimer = 1.6f + RNG.nextFloat() * 2.4f;
    private int blinkPhase = 0;
    private float blinkLeft = 0f;
    private boolean blinkClosed = false;

    private final GroupNode root = new GroupNode();
    private final GroupNode bodyPivot = new GroupNode();
    private final GroupNode bodyRoll = new GroupNode();
    private final GroupNode headPivot = new GroupNode();
    private final GroupNode earR = new GroupNode();
    private final GroupNode earL = new GroupNode();
    private final GroupNode tailPivot = new GroupNode();
    private final GroupNode leg0 = new GroupNode();
    private final GroupNode leg1 = new GroupNode();
    private final GroupNode leg2 = new GroupNode();
    private final GroupNode leg3 = new GroupNode();
    private final List<CubePart> meshes = new ArrayList<>();
    private final float[] viewMat = new float[16];
    private final float[] projMat = new float[16];
    private final float[] vpMat = new float[16];
    private final float[] mvpMat = new float[16];
    private final float[] nrmMat = new float[9];
    private boolean initFailed = false;

    private static final String SELECTED_COAT = pickValue("karma.fox.coat", COAT_IDS, "karma-fox-coat.last");
    private static final String SELECTED_ANIM = pickValue("karma.fox.anim", ANIMS, "karma-fox-anim.last");
    private static final boolean SELECTED_BLINK = Boolean.parseBoolean(System.getProperty("karma.fox.blink", "true"));
    private static volatile boolean bannerLogged = false;

    private final int[] prevVpBuf = new int[4];
    private final float[] prevClearBuf = new float[4];
    private final ByteBuffer prevColorMaskBuf = BufferUtils.createByteBuffer(4);
    private final float[] prevClearDepthBuf = new float[1];

    static {
        System.setProperty("karma.fox.activeCoat", coatShortLabel(SELECTED_COAT));
        System.setProperty("karma.fox.activeAnim", SELECTED_ANIM);
    }

    public KarmaProceduralFox() {
        this.animId = SELECTED_ANIM;
        this.coatId = SELECTED_COAT;
        this.blinkEnabled = SELECTED_BLINK;
        logStartupBannerOnce(null);
        this.startNanos = System.nanoTime();
        this.lastNanos = this.startNanos;
        initGL();
    }

    public static void logStartupBannerOnce() {
        logStartupBannerOnce(null);
    }

    public static void logStartupBannerOnce(String[] args) {
        if (bannerLogged) return;
        synchronized (KarmaProceduralFox.class) {
            if (bannerLogged) return;
            bannerLogged = true;
            printStartupBanner(args, SELECTED_COAT, SELECTED_ANIM, SELECTED_BLINK);
        }
    }

    public static RenderElement createElement(SimpleFont font) {
        return new RenderElement(() -> {
            KarmaProceduralFox fox = new KarmaProceduralFox();
            if (fox.initFailed) {
                return (bb, ctx, frame) -> {};
            }
            return (bb, ctx, frame) -> fox.render(ctx);
        });
    }

    private void initGL() {
        int prevActive = GL32C.glGetInteger(GL32C.GL_ACTIVE_TEXTURE);
        int prevTexActive = GL32C.glGetInteger(GL32C.GL_TEXTURE_BINDING_2D);
        GL32C.glActiveTexture(GL32C.GL_TEXTURE0);
        int prevTex0 = GL32C.glGetInteger(GL32C.GL_TEXTURE_BINDING_2D);
        GL32C.glActiveTexture(prevActive);
        int prevProg = GL32C.glGetInteger(GL32C.GL_CURRENT_PROGRAM);
        int prevDrawFbo = GL32C.glGetInteger(GL32C.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = GL32C.glGetInteger(GL32C.GL_READ_FRAMEBUFFER_BINDING);
        int prevRbo = GL32C.glGetInteger(GL32C.GL_RENDERBUFFER_BINDING);
        int prevVao = GL32C.glGetInteger(GL32C.GL_VERTEX_ARRAY_BINDING);
        int prevVbo = GL32C.glGetInteger(GL32C.GL_ARRAY_BUFFER_BINDING);
        try {
            try {
                int vs = compileShader(GL32C.GL_VERTEX_SHADER, VERT_SRC);
                int fs = compileShader(GL32C.GL_FRAGMENT_SHADER, FRAG_SRC);
                program = GL32C.glCreateProgram();
                GL32C.glAttachShader(program, vs);
                GL32C.glAttachShader(program, fs);
                GL32C.glBindAttribLocation(program, 0, "aPos");
                GL32C.glBindAttribLocation(program, 1, "aNrm");
                GL32C.glBindAttribLocation(program, 2, "aUv");
                GL32C.glLinkProgram(program);
                if (GL32C.glGetProgrami(program, GL32C.GL_LINK_STATUS) == GL32C.GL_FALSE) {
                    throw new IllegalStateException("Shader link failed: " + GL32C.glGetProgramInfoLog(program));
                }
                GL32C.glDeleteShader(vs);
                GL32C.glDeleteShader(fs);
                uMvp = GL32C.glGetUniformLocation(program, "uMvp");
                uNrmMat = GL32C.glGetUniformLocation(program, "uNrmMat");
                uTex = GL32C.glGetUniformLocation(program, "uTex");

                // Load awake + sleep textures for selected coat
                int[] texPair = loadCoatTextures(this.coatId);
                texAwake = texPair[0];
                texSleep = texPair[1];

                // Hierarchy
                bodyPivot.parent = root;
                bodyRoll.parent = bodyPivot;
                headPivot.parent = bodyPivot;
                earR.parent = headPivot;
                earL.parent = headPivot;
                tailPivot.parent = bodyPivot;
                leg0.parent = bodyPivot;
                leg1.parent = bodyPivot;
                leg2.parent = bodyPivot;
                leg3.parent = bodyPivot;

                // Exact 10 Minecraft Fox cubes matching Fox Sprite Studio
                addMesh(bodyRoll, new float[]{-3,0,-3}, new float[]{3,11,3}, new float[]{0,8,0}, new int[][]{
                    {30,21,36,32},{42,21,48,32},{24,21,30,32},{36,21,42,32},{36,21,30,15},{42,15,36,21}
                }, true);
                addMesh(headPivot, new float[]{-4,4,-9}, new float[]{4,10,-3}, new float[]{0,8,-3}, new int[][]{
                    {7,11,15,17},{21,11,29,17},{1,11,7,17},{15,11,21,17},{15,11,7,5},{23,5,15,11}
                }, false);
                addMesh(headPivot, new float[]{-2,4,-12}, new float[]{2,6,-9}, new float[]{0,8,-3}, new int[][]{
                    {9,21,13,23},{16,21,20,23},{6,21,9,23},{13,21,16,23},{13,21,9,18},{17,18,13,21}
                }, false);
                addMesh(earR, new float[]{2,10,-8}, new float[]{4,12,-7}, new float[]{3,10,-7.5f}, new int[][]{
                    {9,2,11,4},{12,2,14,4},{8,2,9,4},{11,2,12,4},{11,2,9,1},{13,1,11,2}
                }, false);
                addMesh(earL, new float[]{-4,10,-8}, new float[]{-2,12,-7}, new float[]{-3,10,-7.5f}, new int[][]{
                    {16,2,18,4},{19,2,21,4},{15,2,16,4},{18,2,19,4},{18,2,16,1},{20,1,18,2}
                }, false);
                addMesh(tailPivot, new float[]{-2,-2,4.75f}, new float[]{2,7,9.75f}, new float[]{0,8,7}, new int[][]{
                    {35,5,39,14},{44,5,48,14},{30,5,35,14},{39,5,44,14},{39,5,35,0},{43,0,39,5}
                }, true);
                int[][] uvL0 = {{15,26,17,32},{19,26,21,32},{13,26,15,32},{17,26,19,32},{17,26,15,24},{19,24,17,26}};
                int[][] uvL1 = {{6,26,8,32},{10,26,12,32},{4,26,6,32},{8,26,10,32},{8,26,6,24},{10,24,8,26}};
                addMesh(leg0, new float[]{1.005f,0,5},  new float[]{3.005f,6,7},  new float[]{2,6,6}, uvL0, false);
                addMesh(leg1, new float[]{-3.005f,0,5}, new float[]{-1.005f,6,7}, new float[]{-2,6,6}, uvL1, false);
                addMesh(leg2, new float[]{1.005f,0,-2}, new float[]{3.005f,6,0},  new float[]{2,6,-1}, uvL0, false);
                addMesh(leg3, new float[]{-3.005f,0,-2},new float[]{-1.005f,6,0}, new float[]{-2,6,-1}, uvL1, false);

                // Fixed 3/4 FRONT orthographic view with generous vertical headroom so break_dance tail tip never clips
                lookAt(viewMat, 0.98f, 0.85f, -2.05f, 0f, 0.52f, 0f, 0f, 1f, 0f);
                ortho(projMat, -1.35f, 1.35f, -1.35f, 1.35f, -10f, 10f);
                mulMat4(vpMat, projMat, viewMat);

                // Private FBO with real GL_DEPTH_COMPONENT24 renderbuffer so cubes occlude properly
                fbo = GL32C.glGenFramebuffers();
                GL32C.glBindFramebuffer(GL32C.GL_FRAMEBUFFER, fbo);
                fboTex = GL32C.glGenTextures();
                GL32C.glBindTexture(GL32C.GL_TEXTURE_2D, fboTex);
                GL32C.glTexImage2D(GL32C.GL_TEXTURE_2D, 0, GL32C.GL_RGBA8, FBO_SIZE, FBO_SIZE, 0, GL32C.GL_RGBA, GL32C.GL_UNSIGNED_BYTE, 0L);
                GL32C.glTexParameteri(GL32C.GL_TEXTURE_2D, GL32C.GL_TEXTURE_MAG_FILTER, GL32C.GL_NEAREST);
                GL32C.glTexParameteri(GL32C.GL_TEXTURE_2D, GL32C.GL_TEXTURE_MIN_FILTER, GL32C.GL_NEAREST);
                GL32C.glFramebufferTexture2D(GL32C.GL_FRAMEBUFFER, GL32C.GL_COLOR_ATTACHMENT0, GL32C.GL_TEXTURE_2D, fboTex, 0);
                fboDepth = GL32C.glGenRenderbuffers();
                GL32C.glBindRenderbuffer(GL32C.GL_RENDERBUFFER, fboDepth);
                GL32C.glRenderbufferStorage(GL32C.GL_RENDERBUFFER, GL32C.GL_DEPTH_COMPONENT24, FBO_SIZE, FBO_SIZE);
                GL32C.glFramebufferRenderbuffer(GL32C.GL_FRAMEBUFFER, GL32C.GL_DEPTH_ATTACHMENT, GL32C.GL_RENDERBUFFER, fboDepth);
                if (GL32C.glCheckFramebufferStatus(GL32C.GL_FRAMEBUFFER) != GL32C.GL_FRAMEBUFFER_COMPLETE) {
                    throw new IllegalStateException("Fox FBO incomplete");
                }

                // Blit quad shader
                int qvs = compileShader(GL32C.GL_VERTEX_SHADER, QUAD_VERT_SRC);
                int qfs = compileShader(GL32C.GL_FRAGMENT_SHADER, QUAD_FRAG_SRC);
                quadProg = GL32C.glCreateProgram();
                try {
                    GL32C.glAttachShader(quadProg, qvs);
                    GL32C.glAttachShader(quadProg, qfs);
                    GL32C.glBindAttribLocation(quadProg, 0, "aPos");
                    GL32C.glBindAttribLocation(quadProg, 1, "aUv");
                    GL32C.glLinkProgram(quadProg);
                    if (GL32C.glGetProgrami(quadProg, GL32C.GL_LINK_STATUS) == GL32C.GL_FALSE) {
                        throw new IllegalStateException("Quad shader link failed: " + GL32C.glGetProgramInfoLog(quadProg));
                    }
                } finally {
                    GL32C.glDeleteShader(qvs);
                    GL32C.glDeleteShader(qfs);
                }
                uRect = GL32C.glGetUniformLocation(quadProg, "uRect");
                uQuadTex = GL32C.glGetUniformLocation(quadProg, "uTex");
                uQuadAlpha = GL32C.glGetUniformLocation(quadProg, "uAlpha");
                zTex = createPixelZTexture();

                // Horizontally mirrored blit quad so the fox faces LEFT (toward screen center)
                float[] qv = {
                    0f, 0f, 1f, 1f,
                    1f, 0f, 0f, 1f,
                    1f, 1f, 0f, 0f,
                    0f, 0f, 1f, 1f,
                    1f, 1f, 0f, 0f,
                    0f, 1f, 1f, 0f
                };
                quadVao = GL32C.glGenVertexArrays();
                quadVbo = GL32C.glGenBuffers();
                GL32C.glBindVertexArray(quadVao);
                GL32C.glBindBuffer(GL32C.GL_ARRAY_BUFFER, quadVbo);
                GL32C.glBufferData(GL32C.GL_ARRAY_BUFFER, BufferUtils.createFloatBuffer(qv.length).put(qv).flip(), GL32C.GL_STATIC_DRAW);
                GL32C.glEnableVertexAttribArray(0);
                GL32C.glVertexAttribPointer(0, 2, GL32C.GL_FLOAT, false, 16, 0L);
                GL32C.glEnableVertexAttribArray(1);
                GL32C.glVertexAttribPointer(1, 2, GL32C.GL_FLOAT, false, 16, 8L);
            } catch (Throwable t) {
                initFailed = true;
                close();
                System.err.println("[KarmaProceduralFox] Init failed: " + t);
            }
        } finally {
            GL32C.glBindFramebuffer(GL32C.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
            GL32C.glBindFramebuffer(GL32C.GL_READ_FRAMEBUFFER, prevReadFbo);
            GL32C.glBindRenderbuffer(GL32C.GL_RENDERBUFFER, prevRbo);
            GL32C.glActiveTexture(GL32C.GL_TEXTURE0);
            GL32C.glBindTexture(GL32C.GL_TEXTURE_2D, prevTex0);
            GL32C.glActiveTexture(prevActive);
            GL32C.glBindTexture(GL32C.GL_TEXTURE_2D, prevTexActive);
            GL32C.glBindBuffer(GL32C.GL_ARRAY_BUFFER, prevVbo);
            GL32C.glBindVertexArray(prevVao);
            GL32C.glUseProgram(prevProg);
        }
    }

    public void close() {
        try {
            for (CubePart m : meshes) {
                if (m.vao != 0) GL32C.glDeleteVertexArrays(m.vao);
                if (m.vbo != 0) GL32C.glDeleteBuffers(m.vbo);
                if (m.ebo != 0) GL32C.glDeleteBuffers(m.ebo);
            }
            meshes.clear();
            cubeOwners.clear();
            if (quadVao != 0) { GL32C.glDeleteVertexArrays(quadVao); quadVao = 0; }
            if (quadVbo != 0) { GL32C.glDeleteBuffers(quadVbo); quadVbo = 0; }
            if (fbo != 0) { GL32C.glDeleteFramebuffers(fbo); fbo = 0; }
            if (fboDepth != 0) { GL32C.glDeleteRenderbuffers(fboDepth); fboDepth = 0; }
            if (fboTex != 0) { GL32C.glDeleteTextures(fboTex); fboTex = 0; }
            if (texAwake != 0) { GL32C.glDeleteTextures(texAwake); texAwake = 0; }
            if (texSleep != 0) { GL32C.glDeleteTextures(texSleep); texSleep = 0; }
            if (zTex != 0) { GL32C.glDeleteTextures(zTex); zTex = 0; }
            if (program != 0) { GL32C.glDeleteProgram(program); program = 0; }
            if (quadProg != 0) { GL32C.glDeleteProgram(quadProg); quadProg = 0; }
        } catch (Throwable ignored) {}
    }

    private void addMesh(GroupNode parent, float[] from, float[] to, float[] pivot, int[][] uvs, boolean preRotate) {
        CubePart m = new CubePart(from, to, pivot, uvs, preRotate);
        m.parent = null;
        // Wrap cube draw via attached GroupNode
        m.localMat[0] = 1f;
        meshes.add(m);
        cubeOwners.add(parent);
    }
    private final List<GroupNode> cubeOwners = new ArrayList<>();

    public void render(RenderElement.DisplayContext ctx) {
        if (initFailed) return;
        float globalA = Math.max(0f, Math.min(1f, RenderElement.globalAlpha / 255.0f));
        if (globalA < 0.01f) return;
        long now = System.nanoTime();
        float dt = Math.max(0f, Math.min((now - lastNanos) / 1e9f, 0.1f));
        lastNanos = now;
        float elapsed = (now - startNanos) / 1e9f;
        float period = "sleep".equals(animId) ? 2.4f : "walk".equals(animId) ? 1.8f : "running_in_circles".equals(animId) ? 1.6f : 1.5f;
        float p = (elapsed % period) / period;

        stepBlink(dt);
        applyAnimation(animId, p);
        updateHierarchy();

        // Save full GL state (including GL_TEXTURE0 separately so unit 0 is never clobbered!)
        int prevDrawFbo = GL32C.glGetInteger(GL32C.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = GL32C.glGetInteger(GL32C.GL_READ_FRAMEBUFFER_BINDING);
        int prevProg = GL32C.glGetInteger(GL32C.GL_CURRENT_PROGRAM);
        int prevVao = GL32C.glGetInteger(GL32C.GL_VERTEX_ARRAY_BINDING);
        int prevActive = GL32C.glGetInteger(GL32C.GL_ACTIVE_TEXTURE);
        int prevTexActive = GL32C.glGetInteger(GL32C.GL_TEXTURE_BINDING_2D);
        GL32C.glActiveTexture(GL32C.GL_TEXTURE0);
        int prevTex0 = GL32C.glGetInteger(GL32C.GL_TEXTURE_BINDING_2D);
        boolean hasSamplers = org.lwjgl.opengl.GL.getCapabilities().OpenGL33;
        int prevSampler0 = hasSamplers ? org.lwjgl.opengl.GL33C.glGetInteger(org.lwjgl.opengl.GL33C.GL_SAMPLER_BINDING) : 0;
        boolean prevDepth = GL32C.glIsEnabled(GL32C.GL_DEPTH_TEST);
        boolean prevDepthMask = GL32C.glGetBoolean(GL32C.GL_DEPTH_WRITEMASK);
        int prevDepthFunc = GL32C.glGetInteger(GL32C.GL_DEPTH_FUNC);
        boolean prevCull = GL32C.glIsEnabled(GL32C.GL_CULL_FACE);
        boolean prevScissor = GL32C.glIsEnabled(GL32C.GL_SCISSOR_TEST);
        boolean prevBlend = GL32C.glIsEnabled(GL32C.GL_BLEND);
        int prevSrcRgb = GL32C.glGetInteger(GL32C.GL_BLEND_SRC_RGB);
        int prevDstRgb = GL32C.glGetInteger(GL32C.GL_BLEND_DST_RGB);
        int prevSrcA = GL32C.glGetInteger(GL32C.GL_BLEND_SRC_ALPHA);
        int prevDstA = GL32C.glGetInteger(GL32C.GL_BLEND_DST_ALPHA);
        int prevArrayBuf = GL32C.glGetInteger(GL32C.GL_ARRAY_BUFFER_BINDING);
        GL32C.glGetIntegerv(GL32C.GL_VIEWPORT, prevVpBuf);
        GL32C.glGetFloatv(GL32C.GL_COLOR_CLEAR_VALUE, prevClearBuf);
        prevColorMaskBuf.clear();
        GL32C.glGetBooleanv(GL32C.GL_COLOR_WRITEMASK, prevColorMaskBuf);
        GL32C.glGetFloatv(GL32C.GL_DEPTH_CLEAR_VALUE, prevClearDepthBuf);

        try {
            // 1. Render 3D fox into private FBO with real 24-bit depth buffer
            GL32C.glBindFramebuffer(GL32C.GL_FRAMEBUFFER, fbo);
            GL32C.glViewport(0, 0, FBO_SIZE, FBO_SIZE);
            GL32C.glDisable(GL32C.GL_SCISSOR_TEST);
            GL32C.glColorMask(true, true, true, true);
            GL32C.glClearColor(0f, 0f, 0f, 0f);
            GL32C.glClearDepth(1.0);
            GL32C.glEnable(GL32C.GL_DEPTH_TEST);
            GL32C.glDepthFunc(GL32C.GL_LESS);
            GL32C.glDepthMask(true);
            GL32C.glClear(GL32C.GL_COLOR_BUFFER_BIT | GL32C.GL_DEPTH_BUFFER_BIT);
            GL32C.glDisable(GL32C.GL_CULL_FACE);
            GL32C.glDisable(GL32C.GL_BLEND);

            GL32C.glUseProgram(program);
            GL32C.glActiveTexture(GL32C.GL_TEXTURE0);
            if (hasSamplers) org.lwjgl.opengl.GL33C.glBindSampler(0, 0);
            boolean useSleep = "sleep".equals(animId) || (blinkEnabled && blinkClosed);
            GL32C.glBindTexture(GL32C.GL_TEXTURE_2D, useSleep ? texSleep : texAwake);
            GL32C.glUniform1i(uTex, 0);

            try (MemoryStack stack = MemoryStack.stackPush()) {
                FloatBuffer mvpBuf = stack.mallocFloat(16);
                FloatBuffer nrmBuf = stack.mallocFloat(9);
                for (int i = 0; i < meshes.size(); i++) {
                    GroupNode owner = cubeOwners.get(i);
                    if (!isVisible(owner)) continue;
                    CubePart m = meshes.get(i);
                    mulMat4(mvpMat, vpMat, owner.worldMat);
                    extractUpper3x3(nrmMat, owner.worldMat);
                    mvpBuf.clear().put(mvpMat).flip();
                    nrmBuf.clear().put(nrmMat).flip();
                    GL32C.glUniformMatrix4fv(uMvp, false, mvpBuf);
                    GL32C.glUniformMatrix3fv(uNrmMat, false, nrmBuf);
                    GL32C.glBindVertexArray(m.vao);
                    GL32C.glDrawElements(GL32C.GL_TRIANGLES, m.indexCount, GL32C.GL_UNSIGNED_INT, 0L);
                }
            }

            // 2. Blit crisp fox quad onto EarlyFramebuffer right above version string
            GL32C.glBindFramebuffer(GL32C.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
            GL32C.glBindFramebuffer(GL32C.GL_READ_FRAMEBUFFER, prevReadFbo);
            GL32C.glViewport(prevVpBuf[0], prevVpBuf[1], prevVpBuf[2], prevVpBuf[3]);
            GL32C.glDisable(GL32C.GL_DEPTH_TEST);
            GL32C.glEnable(GL32C.GL_BLEND);
            GL32C.glBlendFunc(GL32C.GL_SRC_ALPHA, GL32C.GL_ONE_MINUS_SRC_ALPHA);

            float fw = Math.max(1f, prevVpBuf[2]);
            float fh = Math.max(1f, prevVpBuf[3]);
            float box = Math.min(Math.min(fw, fh), Math.max(120f, Math.min(320f, fh * 0.53f)));
            float padX = -24f;
            float padY = -45f; // lowers the fox down right above 1.21.1-21.1.326
            float x1 = 1f - 2f * (padX / fw);
            float x0 = x1 - 2f * (box / fw);
            float y1 = 1f - 2f * (padY / fh);
            float y0 = y1 - 2f * (box / fh);

            GL32C.glUseProgram(quadProg);
            GL32C.glUniform4f(uRect, x0, y0, x1, y1);
            GL32C.glUniform1f(uQuadAlpha, globalA);
            GL32C.glActiveTexture(GL32C.GL_TEXTURE0);
            GL32C.glBindTexture(GL32C.GL_TEXTURE_2D, fboTex);
            GL32C.glUniform1i(uQuadTex, 0);
            GL32C.glBindVertexArray(quadVao);
            GL32C.glDrawArrays(GL32C.GL_TRIANGLES, 0, 6);

            // 3. Floating MC Pixel Zzz above sleeping fox (EarlyFramebuffer is Y-flipped)
            if ("sleep".equals(animId) && zTex != 0) {
                GL32C.glBindTexture(GL32C.GL_TEXTURE_2D, zTex);
                for (int i = 0; i < 3; i++) {
                    float zp = (elapsed * 0.36f + i / 3f) % 1f;
                    float alpha = zp < 0.2f ? (zp / 0.2f) : (zp > 0.72f ? (1f - zp) / 0.28f : 1f);
                    alpha = Math.max(0f, Math.min(1f, alpha)) * globalA;
                    if (alpha < 0.03f) continue;
                    float sizePx = box * (0.08f + 0.045f * zp);
                    float cxPx = (fw - padX - box * 0.50f) + zp * (box * 0.16f) + sin(elapsed * 2.2f + i * 2.1f) * 3f;
                    float cyPx = padY + box * 0.42f + zp * (box * 0.34f);
                    float zx0 = 1f - 2f * ((fw - cxPx + sizePx * 0.5f) / fw);
                    float zx1 = 1f - 2f * ((fw - cxPx - sizePx * 0.5f) / fw);
                    float zy1 = 1f - 2f * ((cyPx - sizePx * 0.5f) / fh);
                    float zy0 = 1f - 2f * ((cyPx + sizePx * 0.5f) / fh);
                    GL32C.glUniform4f(uRect, zx0, zy0, zx1, zy1);
                    GL32C.glUniform1f(uQuadAlpha, alpha);
                    GL32C.glDrawArrays(GL32C.GL_TRIANGLES, 0, 6);
                }
            }
        } finally {
            GL32C.glBindFramebuffer(GL32C.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
            GL32C.glBindFramebuffer(GL32C.GL_READ_FRAMEBUFFER, prevReadFbo);
            GL32C.glViewport(prevVpBuf[0], prevVpBuf[1], prevVpBuf[2], prevVpBuf[3]);
            GL32C.glColorMask(
                    prevColorMaskBuf.get(0) != 0,
                    prevColorMaskBuf.get(1) != 0,
                    prevColorMaskBuf.get(2) != 0,
                    prevColorMaskBuf.get(3) != 0);
            GL32C.glClearColor(prevClearBuf[0], prevClearBuf[1], prevClearBuf[2], prevClearBuf[3]);
            GL32C.glClearDepth(prevClearDepthBuf[0]);
            GL32C.glDepthMask(prevDepthMask);
            GL32C.glDepthFunc(prevDepthFunc);
            if (prevDepth) GL32C.glEnable(GL32C.GL_DEPTH_TEST);
            else GL32C.glDisable(GL32C.GL_DEPTH_TEST);
            if (prevScissor) GL32C.glEnable(GL32C.GL_SCISSOR_TEST);
            else GL32C.glDisable(GL32C.GL_SCISSOR_TEST);
            if (prevCull) GL32C.glEnable(GL32C.GL_CULL_FACE);
            else GL32C.glDisable(GL32C.GL_CULL_FACE);
            GL32C.glBlendFuncSeparate(prevSrcRgb, prevDstRgb, prevSrcA, prevDstA);
            if (!prevBlend) GL32C.glDisable(GL32C.GL_BLEND);
            else GL32C.glEnable(GL32C.GL_BLEND);
            GL32C.glActiveTexture(GL32C.GL_TEXTURE0);
            if (hasSamplers) org.lwjgl.opengl.GL33C.glBindSampler(0, prevSampler0);
            GL32C.glBindTexture(GL32C.GL_TEXTURE_2D, prevTex0);
            GL32C.glActiveTexture(prevActive);
            GL32C.glBindTexture(GL32C.GL_TEXTURE_2D, prevTexActive);
            GL32C.glBindBuffer(GL32C.GL_ARRAY_BUFFER, prevArrayBuf);
            GL32C.glBindVertexArray(prevVao);
            GL32C.glUseProgram(prevProg);
        }
    }

    private static boolean isVisible(GroupNode g) {
        while (g != null) {
            if (!g.visible) return false;
            g = g.parent;
        }
        return true;
    }

    private void stepBlink(float dt) {
        if (!blinkEnabled || "sleep".equals(animId)) {
            blinkClosed = false;
            blinkPhase = 0;
            return;
        }
        if (blinkPhase == 0) {
            blinkTimer -= dt;
            if (blinkTimer <= 0f) {
                blinkPhase = 1;
                blinkLeft = 0.095f + RNG.nextFloat() * 0.045f;
                blinkClosed = true;
            }
        } else if (blinkPhase == 1) {
            blinkLeft -= dt;
            if (blinkLeft <= 0f) {
                if (RNG.nextFloat() < 0.28f) {
                    blinkPhase = 2;
                    blinkLeft = 0.085f + RNG.nextFloat() * 0.05f;
                    blinkClosed = false;
                } else {
                    blinkPhase = 0;
                    blinkClosed = false;
                    blinkTimer = 1.9f + RNG.nextFloat() * 3.1f;
                }
            }
        } else if (blinkPhase == 2) {
            blinkLeft -= dt;
            if (blinkLeft <= 0f) {
                blinkPhase = 3;
                blinkLeft = 0.09f + RNG.nextFloat() * 0.04f;
                blinkClosed = true;
            }
        } else {
            blinkLeft -= dt;
            if (blinkLeft <= 0f) {
                blinkPhase = 0;
                blinkClosed = false;
                blinkTimer = 2.1f + RNG.nextFloat() * 3.2f;
            }
        }
    }

    private void resetPose() {
        root.reset(); bodyPivot.reset(); bodyRoll.reset(); headPivot.reset();
        earR.reset(); earL.reset(); tailPivot.reset();
        leg0.reset(); leg1.reset(); leg2.reset(); leg3.reset();
        bodyPivot.py = 8f * S;
        headPivot.pz = -3f * S;
        earR.px = 3f * S; earR.py = 2f * S; earR.pz = -4.5f * S;
        earL.px = -3f * S; earL.py = 2f * S; earL.pz = -4.5f * S;
        tailPivot.pz = 7f * S;
        leg0.px =  2f * S; leg0.py = -2f * S; leg0.pz =  6f * S;
        leg1.px = -2f * S; leg1.py = -2f * S; leg1.pz =  6f * S;
        leg2.px =  2f * S; leg2.py = -2f * S; leg2.pz = -1f * S;
        leg3.px = -2f * S; leg3.py = -2f * S; leg3.pz = -1f * S;
    }

    private void applyAnimation(String id, float p) {
        resetPose();
        float tau = TAU * p;
        float earFlickR = (p > 0.62f && p < 0.70f) ? sin(((p - 0.62f) / 0.08f) * PI) * 0.24f : 0f;
        float earFlickL = (p > 0.28f && p < 0.35f) ? sin(((p - 0.28f) / 0.07f) * PI) * 0.16f : 0f;
        float lift = 0f;

        switch (id) {
            case "sleep" -> {
                leg0.visible = leg1.visible = leg2.visible = leg3.visible = false;
                float br = sin(tau);
                bodyPivot.py = 3.05f * S;
                bodyPivot.rx = -0.03f; bodyPivot.ry = 0.72f;
                bodyRoll.sx = 1f + 0.025f * br; bodyRoll.sy = 1f + 0.048f * br; bodyRoll.sz = 1f + 0.018f * br;
                headPivot.py = 1.85f * S + 0.008f * (0.5f + 0.5f * sin(tau - 0.35f));
                headPivot.rx = -0.05f + 0.018f * br; headPivot.ry = -0.48f + 0.028f * sin(tau + 0.6f); headPivot.rz = 0.08f + 0.022f * br;
                tailPivot.px = 5.0f * S; tailPivot.py = -0.78f * S; tailPivot.pz = 8.5f * S;
                tailPivot.ry = PI - 0.21f + 0.032f * br;
                earR.rx = earFlickR * 0.45f;
                earL.rx = -0.02f + earFlickL * 0.75f;
            }
            case "idle" -> {
                float b = sin(tau);
                bodyPivot.py = 8.0f * S + 0.008f * sin(tau * 2f);
                bodyPivot.rx = 0.015f * b; bodyPivot.ry = 0.12f * b; bodyPivot.rz = 0.035f * sin(tau - 0.2f);
                bodyRoll.sx = 1f + 0.015f * b; bodyRoll.sy = 1f + 0.028f * b; bodyRoll.sz = 1f + 0.01f * b;
                headPivot.rx = -0.04f + 0.04f * sin(tau * 2f);
                headPivot.ry = sin(tau - 0.25f) * 0.72f + 0.12f * sin(tau * 2f);
                headPivot.rz = 0.13f * sin(tau + 0.7f);
                tailPivot.rx = -0.10f - 0.05f * sin(tau * 2f); tailPivot.ry = 0.28f * sin(tau - 0.6f);
                earR.rx = -0.06f * b + earFlickR; earL.rx = -0.06f * b + earFlickL;
            }
            case "walk" -> {
                float wp = tau * 2f;
                leg0.rx = 0.44f * sin(wp) + 0.05f * sin(wp * 2f);
                leg3.rx = 0.42f * sin(wp + 0.18f) + 0.04f * sin(wp * 2f);
                leg1.rx = 0.44f * sin(wp + PI) + 0.05f * sin(wp * 2f);
                leg2.rx = 0.42f * sin(wp + PI + 0.18f) + 0.04f * sin(wp * 2f);
                bodyPivot.rx = 0.035f * sin(wp * 2f); bodyPivot.ry = 0.045f * sin(wp);
                bodyRoll.rz = 0.05f * sin(wp);
                headPivot.rx = -0.04f + 0.035f * sin(wp * 2f - 0.5f); headPivot.ry = 0.09f * sin(tau);
                tailPivot.rx = -0.10f + 0.04f * sin(wp * 2f - 0.8f); tailPivot.ry = 0.24f * sin(wp - 0.65f);
                lift = (float) Math.pow(Math.max(0f, sin(wp * 2f)), 1.5) * 0.025f;
            }
            case "running_in_circles" -> {
                float R = 0.38f;
                root.px = R * cos(tau); root.pz = -R * sin(tau); root.ry = tau;
                float sp = tau * 4f;
                leg0.rx = 0.50f * (sin(sp) + 0.16f * sin(sp * 2f));
                leg3.rx = 0.48f * (sin(sp + 0.2f) + 0.16f * sin(sp * 2f));
                leg1.rx = 0.50f * (sin(sp + PI) + 0.16f * sin(sp * 2f));
                leg2.rx = 0.48f * (sin(sp + PI + 0.2f) + 0.16f * sin(sp * 2f));
                bodyRoll.rz = 0.18f + 0.04f * sin(sp);
                bodyPivot.rx = 0.06f * sin(sp * 2f);
                headPivot.ry = 0.34f; headPivot.rz = -0.08f;
                tailPivot.rx = -0.22f; tailPivot.ry = -0.40f - 0.18f * sin(sp - 0.4f);
                lift = (float) Math.pow(Math.max(0f, sin(sp * 2f)), 1.35) * 0.06f;
            }
            case "sniff" -> {
                float sn = tau * 6f;
                bodyPivot.py = 7.0f * S; bodyPivot.rx = -0.16f;
                headPivot.py = -1.2f * S; headPivot.pz = -3.2f * S;
                headPivot.rx = 0.45f + 0.09f * sin(sn); headPivot.ry = 0.42f * sin(tau); headPivot.rz = 0.12f * sin(tau * 2f);
                tailPivot.rx = 0.08f; tailPivot.ry = 0.28f * sin(tau * 2f - 0.5f);
                leg2.rx = -0.25f; leg3.rx = -0.25f;
            }
            case "sitting" -> {
                float sb = sin(tau);
                bodyPivot.py = 6.2f * S; bodyPivot.pz = 0.8f * S; bodyPivot.rx = 0.82f;
                bodyRoll.sx = 1f + 0.014f * sb; bodyRoll.sy = 1f + 0.026f * sb;
                headPivot.rx = -0.82f + 0.04f * sb; headPivot.ry = 0.26f * sb; headPivot.rz = 0.10f * sin(tau + 0.5f);
                tailPivot.rx = -0.78f; tailPivot.ry = 0.44f + 0.16f * sin(tau - 0.5f);
                earR.rx = -0.04f * sb + earFlickR; earL.rx = -0.04f * sb + earFlickL;
                leg0.rx = 0.65f; leg1.rx = 0.65f; leg2.rx = -0.82f; leg3.rx = -0.82f;
            }
            case "shake" -> {
                float env = (float) Math.pow(Math.max(0f, sin(p * PI)), 1.6);
                float sh = tau * 6f;
                bodyRoll.rz = 0.16f * env * sin(sh);
                bodyPivot.ry = 0.05f * env * sin(sh - 0.3f);
                headPivot.rx = 0.05f * env; headPivot.ry = 0.14f * env * sin(sh - 0.45f); headPivot.rz = 0.30f * env * sin(sh - 0.35f);
                tailPivot.rx = -0.14f; tailPivot.ry = 0.30f * env * sin(sh - 1.15f); tailPivot.rz = 0.20f * env * sin(sh - 0.95f);
                earR.rx = 0.12f * env; earR.rz = 0.22f * env * sin(sh - 0.25f);
                earL.rx = 0.12f * env; earL.rz = -0.22f * env * sin(sh - 0.25f);
                lift = 0.012f * env * (0.5f - 0.5f * cos(sh * 2f));
            }
            case "happy" -> {
                float hp = tau * 4f;
                float hAir = Math.max(0f, sin(hp));
                lift = 0.13f * (float) Math.pow(hAir, 1.3);
                bodyPivot.rx = 0.09f * sin(hp); bodyPivot.ry = 0.12f * sin(tau * 2f);
                headPivot.rx = -0.15f + 0.09f * sin(hp - 0.3f); headPivot.ry = 0.24f * sin(tau * 2f);
                leg0.rx = 0.34f * sin(hp); leg1.rx = -0.34f * sin(hp);
                leg2.rx = -0.40f * sin(hp); leg3.rx = 0.40f * sin(hp);
                tailPivot.rx = -0.34f; tailPivot.ry = 0.65f * sin(tau * 6f);
            }
            case "break_dance" -> {
                root.ry = tau;
                bodyPivot.py = 9.5f * S; bodyPivot.rx = -PI / 2f;
                headPivot.rx = PI / 2f;
                tailPivot.rx = -0.22f; tailPivot.ry = 0.45f * sin(tau * 2f);
                float k = 0.35f * sin(tau * 4f);
                leg0.rx =  k; leg0.rz =  PI / 2f;
                leg1.rx = -k; leg1.rz = -PI / 2f;
                leg2.rx = -k; leg2.rz =  PI / 2f;
                leg3.rx =  k; leg3.rz = -PI / 2f;
            }
            default -> { // "run"
                float rsp = tau * 3f;
                float airF = Math.max(0f, sin(rsp + 0.7f));
                leg0.rx = 0.66f * sin(rsp + PI) + 0.12f * sin(rsp * 2f);
                leg3.rx = 0.64f * sin(rsp + 0.22f);
                leg1.rx = 0.66f * sin(rsp + PI + 0.22f) + 0.12f * sin(rsp * 2f);
                leg2.rx = 0.64f * sin(rsp);
                bodyPivot.rx = 0.11f * sin(rsp + 0.5f) - 0.03f;
                bodyRoll.rz = 0.055f * sin(rsp);
                headPivot.rx = -0.07f + 0.10f * sin(rsp - 0.35f);
                tailPivot.rx = -0.32f + 0.16f * sin(rsp * 2f - 0.8f); tailPivot.ry = 0.20f * sin(rsp - 0.5f);
                earR.rx = 0.32f; earL.rx = 0.32f;
                lift = (float) Math.pow(airF, 1.8) * 0.095f;
            }
        }
        root.py = lift;
    }

    private void updateHierarchy() {
        root.update();
        bodyPivot.update();
        bodyRoll.update();
        headPivot.update();
        earR.update();
        earL.update();
        tailPivot.update();
        leg0.update();
        leg1.update();
        leg2.update();
        leg3.update();
    }

    private static int[] loadCoatTextures(String coat) throws IOException {
        String awakeRes = switch (coat) {
            case "vf_fox2"  -> "karma-fox/fox2.png";
            case "vf_fox12" -> "karma-fox/fox12.png";
            case "vf_snow4" -> "karma-fox/fox_snow4.png";
            case "vf_snow5" -> "karma-fox/fox_snow5.png";
            default         -> "karma-fox/fox.png";
        };
        String sleepRes = switch (coat) {
            case "vf_fox2"  -> "karma-fox/fox_sleep2.png";
            case "vf_fox12" -> "karma-fox/fox_sleep12.png";
            case "vf_snow4" -> "karma-fox/fox_sleep_snow4.png";
            case "vf_snow5" -> "karma-fox/fox_sleep_snow5.png";
            default         -> null;
        };

        int[] w = new int[1], h = new int[1], comp = new int[1];
        ByteBuffer awakePixels = loadPngRgba(awakeRes, w, h, comp);
        ByteBuffer sleepPixels = null;
        int sw0 = w[0], sh0 = h[0];
        try {
            int[] pal = paletteFor(coat);
            if (sleepRes != null) {
                int[] sw = new int[1], sh = new int[1], sc = new int[1];
                sleepPixels = loadPngRgba(sleepRes, sw, sh, sc);
                sw0 = sw[0];
                sh0 = sh[0];
            } else {
                sleepPixels = MemoryUtil.memAlloc(w[0] * h[0] * 4);
                MemoryUtil.memCopy(awakePixels, sleepPixels);
                makeSleepRgba(sleepPixels, w[0], h[0]);
            }

            if (pal != null) {
                applyCoat(awakePixels, w[0], h[0], pal);
                applyCoat(sleepPixels, sw0, sh0, pal);
            }

            int tA = uploadNearestTexture(awakePixels, w[0], h[0]);
            int tS = uploadNearestTexture(sleepPixels, sw0, sh0);
            return new int[]{tA, tS};
        } finally {
            if (awakePixels != null) STBImage.stbi_image_free(awakePixels);
            if (sleepPixels != null) {
                if (sleepRes != null) STBImage.stbi_image_free(sleepPixels);
                else MemoryUtil.memFree(sleepPixels);
            }
        }
    }

    private static ByteBuffer loadPngRgba(String res, int[] w, int[] h, int[] comp) throws IOException {
        try (InputStream in = KarmaProceduralFox.class.getClassLoader().getResourceAsStream(res)) {
            if (in == null) throw new IOException("Missing fox texture: " + res);
            byte[] bytes = in.readAllBytes();
            ByteBuffer buf = BufferUtils.createByteBuffer(bytes.length).put(bytes).flip();
            ByteBuffer px = STBImage.stbi_load_from_memory(buf, w, h, comp, 4);
            if (px == null) throw new IOException("STB decode failed for " + res + ": " + STBImage.stbi_failure_reason());
            return px;
        }
    }

    private static void makeSleepRgba(ByteBuffer d, int w, int h) {
        if (w < 16 || h < 16) return;
        int fi = (11 * w + 10) * 4;
        byte fr = d.get(fi), fg = d.get(fi + 1), fb = d.get(fi + 2);
        for (int y = 13; y <= 15; y++) {
            for (int x = 6; x <= 15; x++) {
                int i = (y * w + x) * 4;
                int a = d.get(i + 3) & 0xFF;
                int r0 = d.get(i) & 0xFF, g0 = d.get(i + 1) & 0xFF, b0 = d.get(i + 2) & 0xFF;
                int mx = Math.max(r0, Math.max(g0, b0)), mn = Math.min(r0, Math.min(g0, b0));
                double sat0 = mx > 0 ? (mx - mn) / (double) mx : 0.0;
                if (a > 128 && mx > 150 && sat0 < 0.28) {
                    d.put(i, fr); d.put(i + 1, fg); d.put(i + 2, fb);
                }
            }
        }
        int[][] eyes = {{6,14},{7,14},{8,14},{13,14},{14,14},{15,14}};
        for (int[] pt : eyes) {
            int i = (pt[1] * w + pt[0]) * 4;
            d.put(i, (byte) 24); d.put(i + 1, (byte) 18); d.put(i + 2, (byte) 18); d.put(i + 3, (byte) 255);
        }
    }

    private static void applyCoat(ByteBuffer pixels, int w, int h, int[] pal) {
        int total = w * h * 4;
        for (int i = 0; i + 3 < total; i += 4) {
            if ((pixels.get(i + 3) & 0xFF) < 10) continue;
            int r = pixels.get(i) & 0xFF, g = pixels.get(i + 1) & 0xFF, b = pixels.get(i + 2) & 0xFF;
            double lum = (0.299 * r + 0.587 * g + 0.114 * b) / 255.0;
            int maxC = Math.max(r, Math.max(g, b)), minC = Math.min(r, Math.min(g, b));
            double sat = maxC > 0 ? (maxC - minC) / (double) maxC : 0.0;
            int nr, ng, nb;
            if (lum > 0.86 && sat < 0.16) {
                nr = (int) Math.round(pal[6] * lum);
                ng = (int) Math.round(pal[7] * lum);
                nb = (int) Math.round(pal[8] * lum);
            } else if (lum < 0.16) {
                continue;
            } else if (lum < 0.28) {
                double dt = lum / 0.28;
                nr = (int) Math.round(pal[3] * (0.65 + 0.55 * dt));
                ng = (int) Math.round(pal[4] * (0.65 + 0.55 * dt));
                nb = (int) Math.round(pal[5] * (0.65 + 0.55 * dt));
            } else {
                double ft = Math.max(0.45, Math.min(1.28, (lum + 0.15) * 1.12));
                nr = Math.min(255, (int) Math.round(pal[0] * ft));
                ng = Math.min(255, (int) Math.round(pal[1] * ft));
                nb = Math.min(255, (int) Math.round(pal[2] * ft));
            }
            pixels.put(i, (byte) Math.max(0, Math.min(255, nr)));
            pixels.put(i + 1, (byte) Math.max(0, Math.min(255, ng)));
            pixels.put(i + 2, (byte) Math.max(0, Math.min(255, nb)));
        }
    }

    private static int createPixelZTexture() {
        // 6x6 crisp Minecraft Pixel 'Z' (transparent background + subtle 1px bottom-right drop shadow)
        String[] glyph = {
            "ZZZZZ.",
            "...Z..",
            "..Z...",
            ".Z....",
            "ZZZZZ.",
            "......"
        };
        int w = 6, h = 6;
        ByteBuffer buf = BufferUtils.createByteBuffer(w * h * 4);
        for (int y = 0; y < h; y++) {
            int sy = h - 1 - y; // flip vertically for Y-flipped EarlyFramebuffer blit
            for (int x = 0; x < w; x++) {
                int sx = w - 1 - x; // flip horizontally for mirrored quadVao
                char c = glyph[sy].charAt(sx);
                boolean isShadow = (c != 'Z') && sy > 0 && sx > 0 && glyph[sy - 1].charAt(sx - 1) == 'Z';
                if (c == 'Z') {
                    buf.put((byte) 255).put((byte) 255).put((byte) 255).put((byte) 255);
                } else if (isShadow) {
                    buf.put((byte) 32).put((byte) 26).put((byte) 44).put((byte) 150);
                } else {
                    buf.put((byte) 0).put((byte) 0).put((byte) 0).put((byte) 0);
                }
            }
        }
        buf.flip();
        return uploadNearestTexture(buf, w, h);
    }

    private static int uploadNearestTexture(ByteBuffer pixels, int w, int h) {
        int tex = GL32C.glGenTextures();
        GL32C.glBindTexture(GL32C.GL_TEXTURE_2D, tex);
        GL32C.glTexParameteri(GL32C.GL_TEXTURE_2D, GL32C.GL_TEXTURE_MAG_FILTER, GL32C.GL_NEAREST);
        GL32C.glTexParameteri(GL32C.GL_TEXTURE_2D, GL32C.GL_TEXTURE_MIN_FILTER, GL32C.GL_NEAREST);
        GL32C.glTexParameteri(GL32C.GL_TEXTURE_2D, GL32C.GL_TEXTURE_WRAP_S, GL32C.GL_CLAMP_TO_EDGE);
        GL32C.glTexParameteri(GL32C.GL_TEXTURE_2D, GL32C.GL_TEXTURE_WRAP_T, GL32C.GL_CLAMP_TO_EDGE);
        int prevAlign = GL32C.glGetInteger(GL32C.GL_UNPACK_ALIGNMENT);
        int prevRowLen = GL32C.glGetInteger(GL32C.GL_UNPACK_ROW_LENGTH);
        int prevSkipRows = GL32C.glGetInteger(GL32C.GL_UNPACK_SKIP_ROWS);
        int prevSkipPixels = GL32C.glGetInteger(GL32C.GL_UNPACK_SKIP_PIXELS);
        try {
            GL32C.glPixelStorei(GL32C.GL_UNPACK_ALIGNMENT, 1);
            GL32C.glPixelStorei(GL32C.GL_UNPACK_ROW_LENGTH, 0);
            GL32C.glPixelStorei(GL32C.GL_UNPACK_SKIP_ROWS, 0);
            GL32C.glPixelStorei(GL32C.GL_UNPACK_SKIP_PIXELS, 0);
            GL32C.glTexImage2D(GL32C.GL_TEXTURE_2D, 0, GL32C.GL_RGBA, w, h, 0, GL32C.GL_RGBA, GL32C.GL_UNSIGNED_BYTE, pixels);
        } finally {
            GL32C.glPixelStorei(GL32C.GL_UNPACK_ALIGNMENT, prevAlign);
            GL32C.glPixelStorei(GL32C.GL_UNPACK_ROW_LENGTH, prevRowLen);
            GL32C.glPixelStorei(GL32C.GL_UNPACK_SKIP_ROWS, prevSkipRows);
            GL32C.glPixelStorei(GL32C.GL_UNPACK_SKIP_PIXELS, prevSkipPixels);
        }
        return tex;
    }

    private static String coatShortLabel(String id) {
        return switch (id) {
            case "red"      -> "red";
            case "snow"     -> "snow";
            case "vf_fox2"  -> "fox2";
            case "vf_fox12" -> "fox12";
            case "vf_snow4" -> "snow4";
            case "vf_snow5" -> "snow5";
            default         -> id;
        };
    }

    private static final String ASCII_LOGO =
        "  _  __                    _  _         ___                 \n" +
        " | |/ /__ _ _ _ _ __  __ _| \\| |___ ___| __|__ _ _ __ _ ___ \n" +
        " | ' </ _` | '_| '  \\/ _` | .` / -_) _ \\ _/ _ \\ '_/ _` / -_)\n" +
        " |_|\\_\\__,_|_| |_|_|_\\__,_|_|\\_\\___\\___/_|\\___/_| \\__, \\___|\n" +
        "                                                  |___/      ";

    private static String resolveKarmaVersion(String[] args) {
        if (args != null) {
            for (int i = 0; i + 1 < args.length; i++) {
                if ("--fml.neoForgeVersion".equals(args[i])) {
                    if (args[i + 1] != null && !args[i + 1].isBlank()) return args[i + 1];
                }
            }
            for (int i = 0; i + 1 < args.length; i++) {
                if ("--version".equals(args[i])) {
                    if (args[i + 1] != null && !args[i + 1].isBlank()) return args[i + 1];
                }
            }
        }
        String prop = System.getProperty("karma.version");
        if (prop != null && !prop.isBlank()) return prop;
        String fmlProp = System.getProperty("fml.neoForgeVersion");
        if (fmlProp != null && !fmlProp.isBlank()) return fmlProp;
        // ModLauncher passes --fml.neoForgeVersion <ver> on sun.java.command (when not using @argfile)
        String cmd = System.getProperty("sun.java.command", "");
        String[] parts = cmd.split("\\s+");
        for (int i = 0; i + 1 < parts.length; i++) {
            if ("--fml.neoForgeVersion".equals(parts[i]) || "--version".equals(parts[i])) {
                if (!parts[i + 1].isBlank()) return parts[i + 1];
            }
        }
        try {
            Class<?> fml = Class.forName("net.neoforged.fml.loading.FMLLoader");
            Object vi = fml.getMethod("versionInfo").invoke(null);
            Object v = vi.getClass().getMethod("neoForgeVersion").invoke(vi);
            if (v != null && !v.toString().isBlank()) return v.toString();
        } catch (Throwable ignored) {}
        return "1.21.1";
    }

    private static void printStartupBanner(String[] args, String coat, String anim, boolean blink) {
        String ver = resolveKarmaVersion(args);
        String banner = "\n" + ASCII_LOGO + "\nVER: " + ver + "\nFox: " + coatShortLabel(coat) + ". Anim: " + anim;
        try {
            Class<?> lf = Class.forName("org.slf4j.LoggerFactory");
            Object logger = lf.getMethod("getLogger", String.class).invoke(null, "KarmaNeoForge");
            logger.getClass().getMethod("info", String.class).invoke(logger, banner);
        } catch (Throwable ignored) {
            System.out.println(banner);
        }
    }

    private static String pickValue(String prop, String[] values, String fileName) {
        String forced = System.getProperty(prop, "random").trim().toLowerCase(java.util.Locale.ROOT);
        if (!"random".equals(forced)) {
            for (String v : values) {
                if (v.equals(forced)) return v;
            }
        }
        String tmpDir = System.getProperty("java.io.tmpdir");
        Path f = (tmpDir != null && !tmpDir.isBlank()) ? Paths.get(tmpDir, fileName) : null;
        String prev = "";
        if (f != null) {
            try {
                if (Files.isRegularFile(f)) prev = Files.readString(f, StandardCharsets.UTF_8).trim();
            } catch (IOException ignored) {}
        }
        List<String> pool = new ArrayList<>();
        for (String v : values) {
            if (!v.equals(prev)) pool.add(v);
        }
        String chosen = pool.isEmpty() ? values[0] : pool.get(RNG.nextInt(pool.size()));
        if (f != null) {
            try { Files.writeString(f, chosen, StandardCharsets.UTF_8); } catch (IOException ignored) {}
        }
        return chosen;
    }

    private static int compileShader(int type, String src) {
        int s = GL32C.glCreateShader(type);
        GL32C.glShaderSource(s, src);
        GL32C.glCompileShader(s);
        if (GL32C.glGetShaderi(s, GL32C.GL_COMPILE_STATUS) == GL32C.GL_FALSE) {
            String log = GL32C.glGetShaderInfoLog(s);
            GL32C.glDeleteShader(s);
            throw new IllegalStateException("Shader compile error: " + log);
        }
        return s;
    }

    private static float sin(float a) { return (float) Math.sin(a); }
    private static float cos(float a) { return (float) Math.cos(a); }

    // Column-major 4x4 matrix math (no JOML dependency)
    private static void composeYXZ(float[] m, float tx, float ty, float tz, float rx, float ry, float rz, float sx, float sy, float sz) {
        float cx = cos(rx), sx_ = sin(rx);
        float cy = cos(ry), sy_ = sin(ry);
        float cz = cos(rz), sz_ = sin(rz);
        float m00 = cy * cz + sy_ * sx_ * sz_;
        float m01 = cz * sy_ * sx_ - cy * sz_;
        float m02 = cx * sy_;
        float m10 = cx * sz_;
        float m11 = cx * cz;
        float m12 = -sx_;
        float m20 = cy * sx_ * sz_ - cz * sy_;
        float m21 = cy * cz * sx_ + sy_ * sz_;
        float m22 = cx * cy;
        m[0] = m00 * sx; m[1] = m10 * sx; m[2] = m20 * sx; m[3] = 0f;
        m[4] = m01 * sy; m[5] = m11 * sy; m[6] = m21 * sy; m[7] = 0f;
        m[8] = m02 * sz; m[9] = m12 * sz; m[10] = m22 * sz; m[11] = 0f;
        m[12] = tx; m[13] = ty; m[14] = tz; m[15] = 1f;
    }

    private static void mulMat4(float[] out, float[] a, float[] b) {
        for (int c = 0; c < 4; c++) {
            float b0 = b[c * 4], b1 = b[c * 4 + 1], b2 = b[c * 4 + 2], b3 = b[c * 4 + 3];
            out[c * 4]     = a[0] * b0 + a[4] * b1 + a[8]  * b2 + a[12] * b3;
            out[c * 4 + 1] = a[1] * b0 + a[5] * b1 + a[9]  * b2 + a[13] * b3;
            out[c * 4 + 2] = a[2] * b0 + a[6] * b1 + a[10] * b2 + a[14] * b3;
            out[c * 4 + 3] = a[3] * b0 + a[7] * b1 + a[11] * b2 + a[15] * b3;
        }
    }

    private static void extractUpper3x3(float[] out, float[] m) {
        out[0] = m[0]; out[1] = m[1]; out[2] = m[2];
        out[3] = m[4]; out[4] = m[5]; out[5] = m[6];
        out[6] = m[8]; out[7] = m[9]; out[8] = m[10];
    }

    private static void ortho(float[] m, float l, float r, float b, float t, float n, float f) {
        java.util.Arrays.fill(m, 0f);
        m[0] = 2f / (r - l);
        m[5] = 2f / (t - b);
        m[10] = -2f / (f - n);
        m[12] = -(r + l) / (r - l);
        m[13] = -(t + b) / (t - b);
        m[14] = -(f + n) / (f - n);
        m[15] = 1f;
    }

    private static void lookAt(float[] m, float ex, float ey, float ez, float cx, float cy, float cz, float ux, float uy, float uz) {
        float fx = cx - ex, fy = cy - ey, fz = cz - ez;
        float fl = (float) Math.sqrt(fx * fx + fy * fy + fz * fz);
        fx /= fl; fy /= fl; fz /= fl;
        float sx = fy * uz - fz * uy, sy = fz * ux - fx * uz, sz = fx * uy - fy * ux;
        float sl = (float) Math.sqrt(sx * sx + sy * sy + sz * sz);
        sx /= sl; sy /= sl; sz /= sl;
        float vux = sy * fz - sz * fy, vuy = sz * fx - sx * fz, vuz = sx * fy - sy * fx;
        m[0] = sx;  m[1] = vux; m[2] = -fx; m[3] = 0f;
        m[4] = sy;  m[5] = vuy; m[6] = -fy; m[7] = 0f;
        m[8] = sz;  m[9] = vuz; m[10] = -fz; m[11] = 0f;
        m[12] = -(sx * ex + sy * ey + sz * ez);
        m[13] = -(vux * ex + vuy * ey + vuz * ez);
        m[14] =  (fx * ex + fy * ey + fz * ez);
        m[15] = 1f;
    }
}
