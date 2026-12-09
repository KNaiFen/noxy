import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.shader.ShaderLoader;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.objects.DistantObjectRenderer;
import me.cortex.voxy.client.core.rendering.objects.ObjectMesh;
import me.cortex.voxy.client.core.rendering.post.FullscreenBlit;
import me.cortex.voxy.client.iris.IrisShaderPatch.WorldCurvature;
import org.joml.*;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import java.util.function.Function;
import java.lang.Math;
import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL46C.*;

/** Exact production object shaders and FBO lifecycle, without a Minecraft world. */
public class ObjectDepthCheck {
    private static int checks;
    private static final Vector4f RED = new Vector4f(1,0,0,1), GREEN = new Vector4f(0,1,0,1);

    private static final class View extends Viewport<View> {
        View(RenderProperties properties) { super(properties); }
        public GlBuffer getRenderList() { return null; }
    }

    static final class Scene implements AutoCloseable {
        final boolean zero, reverse;
        final RenderProperties properties;
        final View view;
        final Matrix4f sourceProjection;
        final DistantObjectRenderer renderer;
        final ObjectMesh mesh;
        int width, height, sourceDepth, colour, terrain, source, target;
        boolean expectScissor;
        float sourceScale = .5f;

        Scene(boolean zero, boolean reverse, String patch) {
            this(zero,reverse,patch,zero);
        }

        Scene(boolean zero, boolean reverse, String patch, boolean projectionZero) {
            this(zero, reverse, patch, projectionZero, true);
        }

        Scene(boolean zero, boolean reverse, String patch, boolean projectionZero, boolean motion) {
            this(zero, reverse, projectionZero, properties -> new DistantObjectRenderer(properties,null,patch,motion));
        }

        Scene(boolean zero, boolean reverse, boolean projectionZero, Function<RenderProperties, DistantObjectRenderer> createRenderer) {
            this.zero=zero; this.reverse=reverse;
            properties=new RenderProperties(projectionZero,reverse,false);
            glClipControl(GL_LOWER_LEFT,zero?GL_ZERO_TO_ONE:GL_NEGATIVE_ONE_TO_ONE);
            glClearDepth(properties.clearDepth());
            sourceProjection=new Matrix4f().perspective(1,1,reverse?100:.1f,reverse?.1f:100,zero);
            view=new View(properties);
            glPixelStorei(GL_UNPACK_SKIP_PIXELS,3);glPixelStorei(GL_UNPACK_SKIP_ROWS,2);
            renderer=createRenderer.apply(properties);
            if(glGetInteger(GL_UNPACK_SKIP_PIXELS)!=3||glGetInteger(GL_UNPACK_SKIP_ROWS)!=2)throw new AssertionError("Pixel unpack state changed");
            glPixelStorei(GL_UNPACK_SKIP_PIXELS,0);glPixelStorei(GL_UNPACK_SKIP_ROWS,0);
            var vertices=BufferUtils.createFloatBuffer(6*8);
            for (float[] xy : new float[][]{{-1,-1},{1,-1},{1,1},{-1,-1},{1,1},{-1,1}})
                vertices.put(new float[]{xy[0],xy[1],0,0,1,0,(xy[0]+1)/2,(xy[1]+1)/2});
            vertices.flip(); mesh=new ObjectMesh(vertices);
            resize(33,25);
        }

        void resize(int w,int h) {
            if (source!=0) deleteTargets();
            width=w; height=h;
            sourceDepth=texture(GL_DEPTH_COMPONENT32F,w*2,h*2);
            colour=texture(GL_RGBA32F,w,h);
            terrain=texture(GL_DEPTH32F_STENCIL8,w,h);
            source=glCreateFramebuffers(); target=glCreateFramebuffers();
            glNamedFramebufferTexture(source,GL_DEPTH_ATTACHMENT,sourceDepth,0);
            glNamedFramebufferDrawBuffer(source,GL_NONE); glNamedFramebufferReadBuffer(source,GL_NONE);
            glNamedFramebufferTexture(target,GL_DEPTH_STENCIL_ATTACHMENT,terrain,0);
            glNamedFramebufferTexture(target,GL_COLOR_ATTACHMENT0,colour,0);
            glNamedFramebufferDrawBuffer(target,GL_COLOR_ATTACHMENT0);
            for (int fbo:new int[]{source,target})
                if (glCheckNamedFramebufferStatus(fbo,GL_FRAMEBUFFER)!=GL_FRAMEBUFFER_COMPLETE) throw new AssertionError("FBO");
            view.setScreenSize(w,h).setProjection(new Matrix4f().perspective(1,1,reverse?1000:1,reverse?1:1000,properties.isZero2One()))
                    .setVanillaProjection(sourceProjection).setModelView(new Matrix4f()).update();
        }

        void reset(float sourceDistance,float terrainDistance,boolean placeholder) {
            glDisable(GL_SCISSOR_TEST); expectScissor=false;
            glViewport(0,0,width,height);
            glClearDepth(properties.clearDepth());
            // Only the lower-left quarter belongs to the actual source viewport.
            // The opposite-depth padding catches accidental full-texture UV sampling.
            float[] depths=new float[width*height*4]; Arrays.fill(depths,properties.inverseClearDepth());
            float value=Float.isInfinite(sourceDistance)?properties.clearDepth():depth(sourceProjection,sourceDistance);
            for(int y=0;y<Math.round(height*2*sourceScale);y++)
                Arrays.fill(depths,y*width*2,y*width*2+Math.round(width*2*sourceScale),value);
            glTextureSubImage2D(sourceDepth,0,0,0,width*2,height*2,GL_DEPTH_COMPONENT,GL_FLOAT,depths);
            float lod=placeholder?properties.inverseClearDepth():Float.isInfinite(terrainDistance)?properties.clearDepth():depth(view.projection,terrainDistance);
            glClearNamedFramebufferfi(target,GL_DEPTH_STENCIL,0,lod,7);
            glClearNamedFramebufferfv(target,GL_COLOR,0,new float[]{0,0,0,0});
            glEnable(GL_STENCIL_TEST); glStencilFunc(GL_NEVER,0,255);
            glStencilOp(GL_KEEP,GL_KEEP,GL_KEEP);
            glDepthFunc(GL_LESS); glDepthMask(true);
        }

        DistantObjectRenderer.Instance instance(float distance,Vector4f colour,int texture,Matrix4f transform) {
            return new DistantObjectRenderer.Instance(mesh,0,0,-distance,transform,colour,texture,1,1,37);
        }

        void draw(DistantObjectRenderer.Instance... instances) {
            renderer.beginFrame();
            renderer.setInstances(List.of(instances));
            renderer.render(view,source,target,terrain,new int[]{colour},sourceProjection,sourceScale,sourceScale);
            if(!glIsEnabled(GL_STENCIL_TEST)||glGetInteger(GL_DEPTH_FUNC)!=GL_LESS) throw new AssertionError("GL state restoration");
            if(glIsEnabled(GL_SCISSOR_TEST)!=expectScissor) throw new AssertionError("Scissor restoration");
        }

        float depth(Matrix4f projection,float distance) {
            var clip=projection.transform(new Vector4f(0,0,-distance,1));
            return zero?clip.z/clip.w:clip.z/clip.w*.5f+.5f;
        }

        void expect(String name,Vector4f expected,float expectedDepth) {
            glBindFramebuffer(GL_READ_FRAMEBUFFER,target);
            glReadBuffer(GL_COLOR_ATTACHMENT0);
            float[] actual=new float[4],d=new float[1]; int[] stencil=new int[1];
            glReadPixels(width/2,height/2,1,1,GL_RGBA,GL_FLOAT,actual);
            glReadPixels(width/2,height/2,1,1,GL_DEPTH_COMPONENT,GL_FLOAT,d);
            glReadPixels(width/2,height/2,1,1,GL_STENCIL_INDEX,GL_UNSIGNED_INT,stencil);
            if(Math.abs(actual[0]-expected.x)>1e-5||Math.abs(actual[1]-expected.y)>1e-5||
                    Math.abs(actual[2]-expected.z)>1e-5||Math.abs(actual[3]-expected.w)>1e-5||
                    Math.abs(d[0]-expectedDepth)>2e-6||stencil[0]!=7)
                throw new AssertionError(name+" zero="+zero+" reverse="+reverse+" colour="+Arrays.toString(actual)+
                        " depth="+d[0]+" expected="+expectedDepth+" stencil="+stencil[0]);
            error(name); checks++;
        }

        void deleteTargets() { glDeleteFramebuffers(new int[]{source,target}); glDeleteTextures(new int[]{sourceDepth,colour,terrain}); }
        void expectSource(String name,float expected) {
            glBindFramebuffer(GL_READ_FRAMEBUFFER,source); float[] actual=new float[1];
            glReadPixels((int)(width*sourceScale),(int)(height*sourceScale),1,1,GL_DEPTH_COMPONENT,GL_FLOAT,actual);
            if(Math.abs(actual[0]-expected)>2e-6) throw new AssertionError(name+" source depth="+actual[0]+" expected="+expected);
            error(name);checks++;
        }
        void expectMotion(String name,float motionX,float valid) {
            float[] value = new float[4];
            glGetTextureSubImage(renderer.frameMotionTexture(),0,width/2,height/2,0,1,1,1,GL_RGBA,GL_FLOAT,value);
            if (Math.abs(value[0]-motionX)>2e-4 || Math.abs(value[1])>2e-4 || value[3]!=valid)
                throw new AssertionError(name+" motion="+Arrays.toString(value)+" expected="+motionX+","+valid);
            error(name);checks++;
        }
        void expectPalettePixel(String name,float worldX,Vector4f expected,float motionX,float valid) {
            int px=Math.round((worldX*view.projection.m00()/5*.5f+.5f)*width-.5f);
            float[] pixel=new float[4],motion=new float[4];
            glGetTextureSubImage(colour,0,px,height/2,0,1,1,1,GL_RGBA,GL_FLOAT,pixel);
            glGetTextureSubImage(renderer.frameMotionTexture(),0,px,height/2,0,1,1,1,GL_RGBA,GL_FLOAT,motion);
            if(Math.abs(pixel[0]-expected.x)>1e-5||Math.abs(pixel[1]-expected.y)>1e-5||Math.abs(pixel[2]-expected.z)>1e-5||
                    Math.abs(motion[0]-motionX)>2e-4||Math.abs(motion[1])>2e-4||motion[3]!=valid)
                throw new AssertionError(name+" colour="+Arrays.toString(pixel)+" motion="+Arrays.toString(motion));
            error(name);checks++;
        }

        void expectRichPixel(String name, float worldX, int dy, Vector4f expected) {
            int px=Math.round((worldX*view.projection.m00()/5*.5f+.5f)*width-.5f);
            float[] pixel=new float[4];
            glGetTextureSubImage(colour,0,px,height/2+dy,0,1,1,1,GL_RGBA,GL_FLOAT,pixel);
            if (!(Math.abs(pixel[0]-expected.x)<=1e-5 && Math.abs(pixel[1]-expected.y)<=1e-5 &&
                    Math.abs(pixel[2]-expected.z)<=1e-5 && Math.abs(pixel[3]-expected.w)<=1e-5))
                throw new AssertionError(name+" colour="+Arrays.toString(pixel)+" expected="+expected);
            error(name); checks++;
        }

        void followingPixel(String name,float distance,boolean visible) {
            int colourAfter=texture(GL_RGBA32F,width*2,height*2);
            glNamedFramebufferTexture(source,GL_COLOR_ATTACHMENT0,colourAfter,0);
            glNamedFramebufferDrawBuffer(source,GL_COLOR_ATTACHMENT0);
            glClearNamedFramebufferfv(source,GL_COLOR,0,new float[]{0,0,0,0});
            String vert="#version 450 core\nvoid main(){gl_Position=vec4(vec2(gl_VertexID&1,(gl_VertexID>>1)&1)*2-1,0,1);}";
            String frag="#version 450 core\nlayout(location=0) out vec4 colour;uniform float d;void main(){colour=vec4(0,0,1,1);gl_FragDepth=d;}";
            int program=glCreateProgram();
            for(var entry:Map.of(GL_VERTEX_SHADER,vert,GL_FRAGMENT_SHADER,frag).entrySet()) {
                int shader=glCreateShader(entry.getKey());glShaderSource(shader,entry.getValue());glCompileShader(shader);
                if(glGetShaderi(shader,GL_COMPILE_STATUS)==0)throw new AssertionError(glGetShaderInfoLog(shader));
                glAttachShader(program,shader);glDeleteShader(shader);
            }
            glLinkProgram(program);if(glGetProgrami(program,GL_LINK_STATUS)==0)throw new AssertionError(glGetProgramInfoLog(program));
            int vao=glCreateVertexArrays();glBindFramebuffer(GL_FRAMEBUFFER,source);glViewport(0,0,width,height);
            glDisable(GL_STENCIL_TEST);glDisable(GL_SCISSOR_TEST);glEnable(GL_DEPTH_TEST);glDepthFunc(properties.closerEqualDepthCompare());
            glUseProgram(program);glUniform1f(glGetUniformLocation(program,"d"),depth(sourceProjection,distance));
            glBindVertexArray(vao);glDrawArrays(GL_TRIANGLE_STRIP,0,4);
            float[] pixel=new float[4];glReadBuffer(GL_COLOR_ATTACHMENT0);glReadPixels(width/2,height/2,1,1,GL_RGBA,GL_FLOAT,pixel);
            if((pixel[2]>.5f)!=visible)throw new AssertionError(name+" following pixel="+Arrays.toString(pixel));
            glDeleteVertexArrays(vao);glDeleteProgram(program);glDeleteTextures(colourAfter);
            glNamedFramebufferTexture(source,GL_COLOR_ATTACHMENT0,0,0);glNamedFramebufferDrawBuffer(source,GL_NONE);
            error(name);checks++;
        }

        void finalColour() {
            int output=texture(GL_RGBA32F,width*2,height*2);
            glNamedFramebufferTexture(source,GL_COLOR_ATTACHMENT0,output,0);glNamedFramebufferDrawBuffer(source,GL_COLOR_ATTACHMENT0);
            glClearNamedFramebufferfv(source,GL_COLOR,0,new float[]{0,0,0,0});
            var blit=new FullscreenBlit(properties,"voxy:post/blit_texture_depth_cutout.frag",b->b.define("EMIT_COLOUR").define("OBJECT_DEPTH"));
            glBindFramebuffer(GL_FRAMEBUFFER,source);glViewport(0,0,width,height);
            glDisable(GL_STENCIL_TEST);glDisable(GL_SCISSOR_TEST);glEnable(GL_DEPTH_TEST);glDepthFunc(GL_LEQUAL);
            blit.bind();
            glUniformMatrix4fv(1,false,new Matrix4f(view.projection).invert().get(new float[16]));
            glUniformMatrix4fv(2,false,sourceProjection.get(new float[16]));
            glUniform1i(9,1);glUniform2f(10,zero?1:2,zero?0:-1);
            glUniform1f(11,reverse?0:1);
            glBindTextureUnit(0,terrain);glBindTextureUnit(3,colour);glBindTextureUnit(4,renderer.frameDepthTexture());
            glBindSampler(4,0);
            blit.blit();
            float[] pixel=new float[4];glReadBuffer(GL_COLOR_ATTACHMENT0);glReadPixels(width/2,height/2,1,1,GL_RGBA,GL_FLOAT,pixel);
            if(Math.abs(pixel[0]-1)>1e-5||Math.abs(pixel[3]-1)>1e-5)throw new AssertionError("production final mixed clip colour="+Arrays.toString(pixel));
            blit.delete();glDeleteTextures(output);error("production final mixed clip");checks++;
        }
        public void close() { renderer.free(); mesh.free(); view.delete(); deleteTargets(); error("free"); }
    }

    private static int texture(int format,int width,int height) {
        int texture=glCreateTextures(GL_TEXTURE_2D);
        glTextureStorage2D(texture,1,format,width,height);
        glTextureParameteri(texture,GL_TEXTURE_MIN_FILTER,GL_NEAREST);
        glTextureParameteri(texture,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
        return texture;
    }

    private static void error(String name) {
        int error=glGetError(); if(error!=GL_NO_ERROR) throw new AssertionError(name+" GL error 0x"+Integer.toHexString(error));
    }

    private static ObjectMesh richMesh(boolean patched) {
        int end = 4 + 12 * ObjectMesh.RICH_STRIDE;
        var data = BufferUtils.createByteBuffer(end + 4);
        data.putFloat(Float.NaN); // Guard bytes outside the upload and radius scan.
        for (int half = 0; half < 2; half++) {
            boolean left = half == 0;
            int[] rgba = !patched ? new int[]{204,204,204,255} : left ? new int[]{204,102,51,64} : new int[]{51,153,255,192};
            int block = patched ? (left ? 12 : 4) : (left ? 15 : 0);
            int sky = patched ? (left ? 3 : 13) : (left ? 0 : 15);
            for (float[] xy : new float[][]{{0,-1},{1,-1},{1,1},{0,-1},{1,1},{0,1}}) {
                data.putFloat(xy[0]+half-1).putFloat(xy[1]).putFloat(0);
                data.putFloat(0).putFloat(1).putFloat(0).putFloat(xy[0]).putFloat((xy[1]+1)/2);
                for (int channel : rgba) data.put((byte)channel);
                data.put((byte)(block*17)).put((byte)(sky*17)).putShort((short)0).putInt(left ? 10032 : 0);
            }
        }
        data.putFloat(Float.NaN).position(4).limit(end);
        var mesh = ObjectMesh.createRich(data);
        if (!mesh.rich || mesh.parts != 0 || data.position() != 4 || data.limit() != end)
            throw new AssertionError("Rich mesh format or buffer range changed");
        return mesh;
    }

    private static void checkInvalidRichBuffers() {
        int triangle = 3 * ObjectMesh.RICH_STRIDE;
        var wrongOrder = ByteOrder.nativeOrder() == ByteOrder.BIG_ENDIAN ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN;
        var invalid = Map.of(
                "empty", BufferUtils.createByteBuffer(0),
                "incomplete triangle", BufferUtils.createByteBuffer(triangle - 1),
                "NaN", BufferUtils.createByteBuffer(triangle).putFloat(0,Float.NaN),
                "infinity", BufferUtils.createByteBuffer(triangle).putFloat(ObjectMesh.RICH_STRIDE+8,Float.POSITIVE_INFINITY),
                "heap", ByteBuffer.allocate(triangle).order(ByteOrder.nativeOrder()),
                "non-native order", BufferUtils.createByteBuffer(triangle).order(wrongOrder));
        for (var entry : invalid.entrySet()) {
            try {
                ObjectMesh.createRich(entry.getValue()).free();
                throw new AssertionError("Accepted rich buffer: " + entry.getKey());
            } catch (IllegalArgumentException expected) {
                error(entry.getKey()); checks++;
            }
        }
    }

    private static void checkRichDraws(ObjectMesh palette) throws ReflectiveOperationException {
        // Use the production constructor for the full shader matrix without adding a public test API.
        var renderer = DistantObjectRenderer.class.getDeclaredConstructor(RenderProperties.class,
                String.class, String.class, int.class, boolean.class, WorldCurvature.class);
        renderer.setAccessible(true);
        String patch = ShaderLoader.parse("voxy:objects/object.frag") + """

                layout(location=0) out vec4 patchedColour;
                void noxy_emitObjectFragment(NoxyObjectFragmentParameters p) {
                    patchedColour = gl_FragCoord.y < objectSize.y * 0.5 ? p.sampledColour : vec4(p.lightMap,float(p.customId),1.0);
                }
                """;
        var patchMesh = richMesh(true);
        var normalMesh = richMesh(false);
        try {
            for (int flags = 0; flags < 16; flags++) {
                boolean motion = (flags & 1) != 0, curved = (flags & 2) != 0, patched = (flags & 8) != 0;
                String taa = (flags & 4) != 0 ? "vec2 objectTaaShift() { return vec2(0.002,-0.003); }" : null;
                var curvature = curved ? new WorldCurvature(1,true,32768,256) : WorldCurvature.OFF;
                String label = " [flags=" + flags + "]";
                try (var s = new Scene(false,false,false,properties -> {
                    try {
                        return renderer.newInstance(properties,taa,patched ? patch : null,1,motion,curvature);
                    } catch (ReflectiveOperationException failure) {
                        throw new AssertionError("Object shader setup" + label,failure);
                    }
                })) {
                    s.resize(101,65);
                    var colour = patched ? new Vector4f(.5f,.75f,.25f,.8f) : new Vector4f(1);
                    var legacy = new Vector4f(.3f,.6f,.9f,.8f);
                    var part = new Vector4f(.9f,.4f,.2f,.7f);
                    Matrix4fc[] parts = {new Matrix4f().translation(-.55f,0,0).scale(.45f),
                            new Matrix4f().translation(.55f,0,0).scale(.45f)};
                    s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);
                    s.draw(new DistantObjectRenderer.Instance(patched ? patchMesh : normalMesh,0,0,-5,new Matrix4f(),colour,0,.35f,.55f,10000),
                            new DistantObjectRenderer.Instance(s.mesh,-2,0,-5,new Matrix4f().scaling(.65f),legacy,0,.4f,.8f,5007),
                            new DistantObjectRenderer.Instance(palette,2,0,-5,new Matrix4f(),part,0,.5f,.2f,7009,0,parts));
                    Vector4f left = new Vector4f(.8f*colour.x,.4f*colour.y,.2f*colour.z,1);
                    Vector4f right = new Vector4f(.2f*colour.x,.6f*colour.y,colour.z,1);
                    float shade = curved ? .6f : 1;
                    s.expectRichPixel("rich left tint or warm block light"+label,-.5f,-4,
                            patched ? left : new Vector4f(.8f*shade,.8f*shade*.84f,.8f*shade*.62f,1));
                    s.expectRichPixel("rich right tint or neutral sky light"+label,.5f,-4,
                            patched ? right : new Vector4f(.8f*shade,.8f*shade,.8f*shade,1));
                    s.expectRichPixel("legacy tint after rich"+label,-2,-4,
                            new Vector4f(legacy).mul(patched ? 1 : shade*.8f).setComponent(3,1));
                    s.expectRichPixel("palette tint after rich"+label,1.45f,-4,
                            new Vector4f(part).mul(patched ? 1 : shade*.5f).setComponent(3,1));
                    if (patched) {
                        s.expectRichPixel("rich left light and material"+label,-.5f,4,new Vector4f(12/15f,3/15f,10032,1));
                        s.expectRichPixel("rich right light and fallback material"+label,.5f,4,new Vector4f(4/15f,13/15f,10000,1));
                        s.expectRichPixel("legacy light and material after rich"+label,-2,4,new Vector4f(.4f,.8f,5007,1));
                        s.expectRichPixel("palette light and material after rich"+label,1.45f,4,new Vector4f(.5f,.2f,7009,1));
                    }
                    if (flags == 8) {
                        s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);
                        colour.w = .3f;
                        s.draw(new DistantObjectRenderer.Instance(patchMesh,0,0,-5,new Matrix4f(),colour,0,1,1,10000));
                        s.expectRichPixel("combined alpha cuts out left half",-.5f,-4,new Vector4f(0));
                        s.expectRichPixel("combined alpha keeps right half opaque",.5f,-4,right);
                    }
                }
            }
        } finally { normalMesh.free(); patchMesh.free(); }
    }

    static void checkActiveSourceBounds(Scene scene, SplittableRandom rng) {
        int backingWidth = scene.width * 2, backingHeight = scene.height * 2;
        int activeWidth = rng.nextInt(scene.width / 2, backingWidth);
        int activeHeight = rng.nextInt(scene.height / 2, backingHeight);
        scene.reset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, false);
        glClearTexImage(scene.sourceDepth, 0, GL_DEPTH_COMPONENT, GL_FLOAT, new float[]{1});
        scene.renderer.beginFrame();
        scene.renderer.setInstances(List.of(scene.instance(3, RED, 0, new Matrix4f())));
        scene.renderer.render(scene.view, scene.source, scene.target, scene.terrain,
                new int[]{scene.colour}, scene.sourceProjection,
                (float) activeWidth / backingWidth, (float) activeHeight / backingHeight);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, scene.source);
        float[] depth = new float[backingWidth * backingHeight];
        glReadPixels(0, 0, backingWidth, backingHeight, GL_DEPTH_COMPONENT, GL_FLOAT, depth);
        var expected = scene.depth(scene.sourceProjection, 3);
        if (Math.abs(depth[(activeHeight / 2) * backingWidth + activeWidth / 2] - expected) > 2e-6) {
            throw new AssertionError("source bridge missed the active center");
        }
        for (int y = 0; y < backingHeight; y++) for (int x = 0; x < backingWidth; x++) {
            if ((x >= activeWidth || y >= activeHeight) && depth[y * backingWidth + x] != 1) {
                throw new AssertionError("source bridge wrote outside the SR region");
            }
        }
        error("random SR active area");
    }

    public static void main(String[] args) throws ReflectiveOperationException {
        if (RenderProperties.getRenderProperties().isZero2One()) throw new AssertionError("No context must use default clip depth");
        if(!glfwInit()) throw new AssertionError("GLFW");
        glfwWindowHint(GLFW_VISIBLE,GLFW_FALSE); glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR,4); glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR,6);
        long window=glfwCreateWindow(64,64,"Noxy object depth",0,0); if(window==0) throw new AssertionError("GL context");
        glfwMakeContextCurrent(window); GL.createCapabilities(); com.mojang.blaze3d.systems.RenderSystem.initRenderThread();
        if (RenderProperties.getRenderProperties().isZero2One()) throw new AssertionError("Default OpenGL clip depth is negative one to one");
        glClipControl(GL_LOWER_LEFT, GL_ZERO_TO_ONE);
        if (!RenderProperties.getRenderProperties().isZero2One()) throw new AssertionError("Zero-to-one clip mode not detected");
        glClipControl(GL_LOWER_LEFT, GL_NEGATIVE_ONE_TO_ONE);
        if (RenderProperties.getRenderProperties().isZero2One()) throw new AssertionError("Clip mode was cached");
        var clear=new Vector4f(0,0,0,0); var identity=new Matrix4f();
        for(boolean zero:new boolean[]{false,true}) for(boolean reverse:new boolean[]{false,true}) {
            try(var s=new Scene(zero,reverse,null)) {
                s.reset(5,Float.POSITIVE_INFINITY,true);
                s.draw(s.instance(3,RED,0,identity)); s.expect("source front replaces NEAR",RED,s.depth(s.view.projection,3));
                s.expectSource("source bridge near",s.depth(s.sourceProjection,3));
                s.followingPixel("following entity behind",4,false);
                s.followingPixel("following entity front",2,true);
                s.reset(5,Float.POSITIVE_INFINITY,true);
                s.draw(s.instance(10,RED,0,identity)); s.expect("source occludes",clear,s.properties.inverseClearDepth());
                s.reset(40,10,false);
                s.draw(s.instance(20,RED,0,identity)); s.expect("Sable behind LOD: farther object occluded",clear,s.depth(s.view.projection,10));
                s.reset(40,Float.POSITIVE_INFINITY,false);
                s.draw(s.instance(20,RED,0,identity)); s.expect("Sable FAR placeholder allows front object",RED,s.depth(s.view.projection,20));
                s.reset(Float.POSITIVE_INFINITY,40,false);
                s.draw(s.instance(10,RED,0,identity)); s.expect("mountain front",RED,s.depth(s.view.projection,10));
                s.reset(Float.POSITIVE_INFINITY,40,false);
                s.draw(s.instance(60,RED,0,identity)); s.expect("mountain behind",clear,s.depth(s.view.projection,40));
                s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);
                s.draw(s.instance(160,RED,0,new Matrix4f().scaling(20))); s.expect("outside source far",RED,s.depth(s.view.projection,160));
                s.expectSource("source bridge far clipped",s.properties.clearDepth());
                for(boolean nearFirst:new boolean[]{false,true}) {
                    s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);
                    var near=s.instance(5,GREEN,0,identity); var far=s.instance(10,RED,0,identity);
                    if(nearFirst)s.draw(near,far);else s.draw(far,near);
                    s.expect("object mutual occlusion "+nearFirst,GREEN,s.depth(s.view.projection,5));
                }
                int transparent=texture(GL_RGBA8,1,1); glTextureSubImage2D(transparent,0,0,0,1,1,GL_RGBA,GL_UNSIGNED_BYTE,new int[]{0});
                s.reset(Float.POSITIVE_INFINITY,40,false);
                s.draw(s.instance(10,RED,transparent,identity)); s.expect("cutout leaves scene depth",clear,s.depth(s.view.projection,40));
                glDeleteTextures(transparent);
                s.reset(Float.POSITIVE_INFINITY,40,false);
                s.draw(s.instance(10,RED,0,identity)); s.expect("before movement",RED,s.depth(s.view.projection,10));
                s.reset(Float.POSITIVE_INFINITY,40,false);
                glEnable(GL_SCISSOR_TEST);glScissor(0,0,1,1);s.expectScissor=true;
                s.draw(s.instance(10,RED,0,new Matrix4f().translation(3,0,0)));
                s.expect("next frame clears old coverage",clear,s.depth(s.view.projection,40));
                s.resize(47,31); s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);
                s.draw(s.instance(5,GREEN,0,identity)); s.expect("resize",GREEN,s.depth(s.view.projection,5));
                s.reset(Float.POSITIVE_INFINITY,40,false); s.draw();
                s.expect("no instances skips merge",clear,s.depth(s.view.projection,40));
            }
        }
        for (boolean zero : new boolean[]{false, true}) try (var s = new Scene(zero, false, null)) {
            float fov = (float)(2 * Math.atan(1.0 / 38.188));
            s.sourceProjection.identity().perspective(fov, 1, .1f, 100, zero);
            s.view.setProjection(new Matrix4f().perspective(fov, 1, 1, 1000, zero)).update();
            // A section's origin can be outside a spyglass frustum while its offset geometry is inside.
            if (!s.view.frustum.testSphere(0, -9.62f, -60, 16)) throw new AssertionError("Zoomed section sphere was culled");
            checks++;
            var vertices = BufferUtils.createFloatBuffer(6 * 8);
            for (float[] xy : new float[][]{{-1,-1},{1,-1},{1,1},{-1,-1},{1,1},{-1,1}})
                vertices.put(new float[]{xy[0] - 4,xy[1],0,0,1,0,(xy[0]+1)/2,(xy[1]+1)/2});
            vertices.flip(); var offsetMesh = new ObjectMesh(vertices);
            try {
                s.reset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, false);
                s.draw(new DistantObjectRenderer.Instance(offsetMesh,4,0,-60,new Matrix4f(),RED,0,1,1,37));
                s.expect("zoomed offset mesh " + zero, RED, s.depth(s.view.projection,60));
            } finally { offsetMesh.free(); }
        }
        String patch=ShaderLoader.parse("voxy:objects/object.frag")+"\nlayout(location=0) out vec4 patchedColour;\n"+
                "void noxy_emitObjectFragment(NoxyObjectFragmentParameters p) { patchedColour=vec4(p.lightMap,p.customId==37u?1.0:0.0,p.sampledColour.a); }\n";
        try(var s=new Scene(true,false,patch)) {
            s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);
            s.draw(s.instance(5,RED,0,identity)); s.expect("material patch",new Vector4f(1,1,1,1),s.depth(s.view.projection,5));
        }
        try(var s=new Scene(false,false,null,true)) {
            s.reset(5,Float.POSITIVE_INFINITY,true);
            s.draw(s.instance(3,RED,0,identity));s.expect("Z01 projection N11 clip",RED,s.depth(s.view.projection,3));
            s.expectSource("mixed clip bridge",s.depth(s.sourceProjection,3));
            s.finalColour();
        }
        for(float scale:new float[]{.5f,1f}) try(var s=new Scene(false,false,null)) {
            s.sourceScale=scale;
            s.reset(5,Float.POSITIVE_INFINITY,true);
            s.draw(s.instance(3,RED,0,identity));
            s.expect("active source region "+scale,RED,s.depth(s.view.projection,3));
            s.expectSource("bridge active source region "+scale,s.depth(s.sourceProjection,3));
            s.reset(5,Float.POSITIVE_INFINITY,true);
            s.draw(s.instance(10,RED,0,identity));
            s.expect("scaled source occlusion "+scale,clear,s.properties.inverseClearDepth());
            if(scale==.5f) {
                s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);
                // Clear unused backing to sky as SR does; bridge must not create a second large silhouette.
                glClearTexImage(s.sourceDepth,0,GL_DEPTH_COMPONENT,GL_FLOAT,new float[]{1});
                s.draw(s.instance(3,RED,0,new Matrix4f().translation(1.2f,.7f,0)));
                glBindFramebuffer(GL_READ_FRAMEBUFFER,s.source);
                float[] padding=new float[s.width*s.height];
                glReadPixels(s.width,s.height,s.width,s.height,GL_DEPTH_COMPONENT,GL_FLOAT,padding);
                for(float d:padding) if(d!=1)throw new AssertionError("bridge wrote outside SR active source");
                error("SR padding unchanged");checks++;
            }
        }
        try(var s=new Scene(false,false,null)) {
            var first=new DistantObjectRenderer.Instance(s.mesh,0,0,-5,identity,RED,0,1,1,37,1);
            s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);s.draw(first);
            s.expectMotion("new object resets history",0,-1);
            var moved=new DistantObjectRenderer.Instance(s.mesh,.2,0,-5,identity,RED,0,1,1,37,1);
            s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);s.draw(moved);
            s.expectMotion("object motion previous minus current",-s.view.projection.m00()*.2f/5*.5f,1);
            s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);
            s.view.setModelView(new Matrix4f().translation(-.1f,0,0)).update();s.draw(moved);
            s.expectMotion("camera and object history share projection",s.view.projection.m00()*.1f/5*.5f,1);
            s.view.setModelView(new Matrix4f()).update();
            int alternate=texture(GL_RGBA8,1,1);glClearTexImage(alternate,0,GL_RGBA,GL_UNSIGNED_BYTE,new int[]{-1});
            s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);
            s.draw(new DistantObjectRenderer.Instance(s.mesh,.2,0,-5,identity,RED,alternate,1,1,37,1));
            s.expectMotion("skin texture replacement resets history",0,-1);glDeleteTextures(alternate);
            s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);s.draw();
            if(s.renderer.frameMotionTexture()!=0)throw new AssertionError("empty frame exposes old motion");checks++;
            s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);s.draw(moved);
            s.expectMotion("missing draw invalidates history",0,-1);
            s.resize(47,31);s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);s.draw(moved);
            s.expectMotion("resize invalidates history",0,-1);
        }
        try(var s=new Scene(false,false,null,false,false)) {
            s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);s.draw(s.instance(5,RED,0,identity));
            s.expect("ordinary has no motion output",RED,s.depth(s.view.projection,5));
            if(s.renderer.frameMotionTexture()!=0)throw new AssertionError("Unused ordinary motion allocated");checks++;
        }
        var paletteData=BufferUtils.createFloatBuffer(12*9);
        for(int part=0;part<2;part++) for(float[] xy:new float[][]{{-1,-1},{1,-1},{1,1},{-1,-1},{1,1},{-1,1}})
            paletteData.put(new float[]{xy[0],xy[1],0,0,1,0,part==0?.25f:.75f,.5f,part});
        paletteData.flip();
        String normalPatch=ShaderLoader.parse("voxy:objects/object.frag")+"\nlayout(location=0) out vec4 patchedColour;\n"+
                "void noxy_emitObjectFragment(NoxyObjectFragmentParameters p) { patchedColour=vec4(abs(p.normal),1.0); }\n";
        var normalRig=new ObjectMesh(paletteData,2,2.5f);
        try(var s=new Scene(false,false,normalPatch)) {
            int colours=texture(GL_RGBA32F,2,1);
            glTextureSubImage2D(colours,0,0,0,2,1,GL_RGBA,GL_FLOAT,new float[]{1,0,0,1,0,1,0,1});
            Matrix4fc[] parts={new Matrix4f().translation(-.6f,0,0).scale(.35f),new Matrix4f().translation(.6f,0,0).rotateZ((float)Math.PI/2).scale(.35f)};
            s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);
            s.draw(new DistantObjectRenderer.Instance(normalRig,0,0,-5,identity,RED,colours,1,1,37,100,parts));
            s.expectPalettePixel("palette first part normal/reset",-.6f,new Vector4f(0,1,0,1),0,-1);
            s.expectPalettePixel("palette second part rotated normal/reset",.6f,new Vector4f(1,0,0,1),0,-1);
            Matrix4fc[] moved={new Matrix4f(parts[0]).translateLocal(.1f,0,0),new Matrix4f(parts[1]).translateLocal(-.2f,0,0)};
            s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);
            s.draw(new DistantObjectRenderer.Instance(normalRig,0,0,-5,identity,RED,colours,1,1,37,100,moved));
            s.expectPalettePixel("palette first part independent motion",-.5f,new Vector4f(0,1,0,1),-s.view.projection.m00()*.1f/10,1);
            s.expectPalettePixel("palette second part independent motion",.4f,new Vector4f(1,0,0,1),s.view.projection.m00()*.2f/10,1);
            s.resize(47,31);s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);
            s.draw(new DistantObjectRenderer.Instance(normalRig,0,0,-5,identity,RED,colours,1,1,37,100,moved));
            s.expectPalettePixel("palette resize resets history",-.5f,new Vector4f(0,1,0,1),0,-1);
            glDeleteTextures(colours);
        } finally { normalRig.free(); }
        paletteData.rewind();
        var colourRig=new ObjectMesh(paletteData,2,2.5f);
        try(var s=new Scene(false,false,null)) {
            int colours=texture(GL_RGBA32F,2,1);
            glTextureSubImage2D(colours,0,0,0,2,1,GL_RGBA,GL_FLOAT,new float[]{1,0,0,1,0,1,0,1});
            Matrix4fc[] parts={new Matrix4f().translation(-.6f,0,0).scale(.35f),new Matrix4f().translation(.6f,0,0).scale(.35f)};
            s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);
            s.draw(new DistantObjectRenderer.Instance(colourRig,0,0,-5,identity,new Vector4f(1),colours,1,1,37,200,parts));
            s.expectPalettePixel("palette first part texture",-.6f,RED,0,-1);
            s.expectPalettePixel("palette second part texture",.6f,GREEN,0,-1);
            float[] offsets={.5f,0,-.5f,0};
            s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);
            s.draw(new DistantObjectRenderer.Instance(colourRig,0,0,-5,identity,new Vector4f(1),colours,1,1,37,200,parts,offsets));
            s.expectPalettePixel("palette UV first part changes texture only",-.6f,GREEN,0,1);
            s.expectPalettePixel("palette UV second part changes texture only",.6f,RED,0,1);
            s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);
            s.draw(new DistantObjectRenderer.Instance(colourRig,0,0,-5,identity,new Vector4f(1),colours,1,1,37,200,parts));
            s.expectPalettePixel("palette null UV clears previous first offset",-.6f,RED,0,1);
            s.expectPalettePixel("palette null UV clears previous second offset",.6f,GREEN,0,1);
            s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);
            s.draw(new DistantObjectRenderer.Instance(colourRig,-1,0,-5,identity,new Vector4f(1),colours,1,1,37,201,parts,offsets),
                    new DistantObjectRenderer.Instance(colourRig,1,0,-5,identity,new Vector4f(1),colours,1,1,37,202,parts));
            s.expectPalettePixel("palette UV instance offset",-.4f,RED,0,-1);
            s.expectPalettePixel("palette default UV following instance",.4f,RED,0,-1);
            Matrix4fc[] moved={new Matrix4f(parts[0]).translateLocal(.1f,0,0),new Matrix4f(parts[1]).translateLocal(-.2f,0,0)};
            s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);
            s.draw(new DistantObjectRenderer.Instance(colourRig,0,0,-5,identity,new Vector4f(1),colours,1,1,37,200,parts,offsets));
            s.reset(Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,false);
            s.draw(new DistantObjectRenderer.Instance(colourRig,0,0,-5,identity,new Vector4f(1),colours,1,1,37,200,moved));
            s.expectPalettePixel("palette UV change preserves first geometric motion",-.5f,RED,-s.view.projection.m00()*.1f/10,1);
            s.expectPalettePixel("palette UV change preserves second geometric motion",.4f,GREEN,s.view.projection.m00()*.2f/10,1);
            glDeleteTextures(colours);
            checkRichDraws(colourRig);
        } finally { colourRig.free(); }
        checkInvalidRichBuffers();
        error("complete"); glfwDestroyWindow(window); glfwTerminate();
        System.out.println("OBJECT_DEPTH_GPU_PASS checks="+checks+" clip conventions=2 reverse Z=2, source UV scale, NEAR replacement, LOD, beyond far, mutual occlusion, cutout, frame clear, resize/free, material patch, stencil preserved, rich vertex shader combinations=16");
    }
}
