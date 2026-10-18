import java.nio.file.Files;
import java.nio.file.Path;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import me.cortex.voxy.client.core.gl.shader.Shader;
import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.client.core.gl.shader.ShaderLoader;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import static org.lwjgl.opengl.GL46C.*;

/** Sidecar plus real Noxy fragment under controlled tint injection; Photon callback is not executed. */
public final class WaterTintGpuPrototype {
    static int shader(int type, String file) throws Exception {
        int shader=glCreateShader(type);
        glShaderSource(shader,Files.readString(Path.of("../../tools/render-checks/"+file)));
        glCompileShader(shader);
        if(glGetShaderi(shader,GL_COMPILE_STATUS)==0)throw new AssertionError(glGetShaderInfoLog(shader));
        return shader;
    }
    static int rgba(int r,int g,int b) { return r|(g<<8)|(b<<16)|0xFF000000; }
    static String function(String source,String signature) {
        int start=source.indexOf(signature),open=source.indexOf('{',start),depth=1,end=open+1;
        if(start<0||open<0)throw new AssertionError("Photon function missing "+signature);
        while(depth>0){char c=source.charAt(end++);if(c=='{')depth++;if(c=='}')depth--;}
        return source.substring(start,end)+"\n";
    }
    static void photonWaterFunctions(int framebuffer,int texture,int vao) throws Exception {
        Path root=Path.of(System.getenv("PHOTON_ROOT"));
        String fog=Files.readString(root.resolve("shaders/include/fog/simple_fog.glsl"));
        String water=Files.readString(root.resolve("shaders/include/misc/distant_water.glsl"));
        String encoding=Files.readString(root.resolve("shaders/include/utility/encoding.glsl"));
        String color=Files.readString(root.resolve("shaders/include/utility/color.glsl"));
        String phase=Files.readString(root.resolve("shaders/include/utility/phase_functions.glsl"));
        String support="""
            const float eps=1e-6;const float pi=3.141592653589793;const float isotropic_phase=.25/pi;
            #define WATER_ABSORPTION_R 0.2
            #define WATER_ABSORPTION_G 0.07
            #define WATER_ABSORPTION_B 0.03
            #define WATER_SCATTERING 0.01
            const vec3 blocklight_color=vec3(1,.8,.6);const float blocklight_scale=1;
            const vec3 light_color=vec3(1,.9,.8),ambient_color=vec3(.2,.25,.3),light_dir=vec3(0,1,0);
            vec3 max0(vec3 x){return max(x,vec3(0));}float sqr(float x){return x*x;}vec3 sqr(vec3 x){return x*x;}
            float cube(float x){return x*x*x;}float pow1d5(float x){return x*sqrt(x);}float rcp(float x){return 1/x;}
            vec4 common_fog(float d,bool ignored){return vec4(0,0,0,1);}vec3 purkinje_shift(vec3 c,vec2 l){return c;}
            """;
        String matrix=color.substring(color.indexOf("const mat3 xyz_to_rec2020"),color.indexOf("const mat3 rec2020_to_xyz"))
                +color.substring(color.indexOf("const mat3 rec709_to_xyz"),color.indexOf("// Rec. 2020"))
                +"const mat3 rec709_to_working_color=rec709_to_xyz*xyz_to_rec2020;\n";
        String functions=support+matrix+function(color,"vec3 srgb_eotf_inv(")+function(phase,"float henyey_greenstein_phase(")
                +function(encoding,"float pack_unorm_2x8(vec2")+function(encoding,"vec2 unpack_unorm_2x8(")
                +function(fog,"vec3 biome_water_coeff(")+function(fog,"mat2x3 water_fog_simple(")+function(water,"vec4 draw_distant_water(");
        float[][] results=new float[2][12];float maxRoundtrip=0;
        for(int enabled=0;enabled<2;enabled++) {
            var shader=Shader.make().addSource(ShaderType.VERTEX,"#version 460 core\nvoid main(){vec2 p=vec2[](vec2(0,0),vec2(1,0),vec2(1,1),vec2(0,1))[gl_VertexID];gl_Position=vec4(p*2-1,0,1);}")
                    .addSource(ShaderType.FRAGMENT,"#version 460 core\n"+(enabled==1?"#define BIOME_WATER_COLOR\n":"")+functions+"""
                        layout(location=0)out vec4 result;uniform vec3 inputTint;uniform int mode;
                        void main(){vec2 rg=unpack_unorm_2x8(pack_unorm_2x8(inputTint.rg));vec2 ba=unpack_unorm_2x8(pack_unorm_2x8(vec2(inputTint.b,.35)));vec3 tint=vec3(rg,ba.x);
                        if(mode==0){result=vec4(tint,ba.y);return;}result=draw_distant_water(vec3(.5),vec3(0,0,-32),vec3(0),vec3(0,0,-1),vec3(0,1,0),tint,vec2(.2,.8),32,8);}
                        """).compile();
            shader.bind();glBindFramebuffer(GL_FRAMEBUFFER,framebuffer);glViewport(0,0,36,9);glBindVertexArray(vao);
            for(int tint=0;tint<3;tint++) {
                float[] rgb=tint==0?new float[]{.2f,.4f,.8f}:tint==1?new float[]{.7f,.25f,.2f}:new float[]{.4f,.6f,.7f};
                glUniform3f(glGetUniformLocation(shader.id(),"inputTint"),rgb[0],rgb[1],rgb[2]);
                for(int mode=0;mode<2;mode++) {
                    glUniform1i(glGetUniformLocation(shader.id(),"mode"),mode);glDrawArrays(GL_TRIANGLE_FAN,0,4);
                    float[] pixel=new float[36*9*4];glGetTextureImage(texture,0,GL_RGBA,GL_FLOAT,pixel);
                    if(mode==0)for(int c=0;c<4;c++){float expected=Math.round((c==3?.35f:rgb[c])*255)/255f;maxRoundtrip=Math.max(maxRoundtrip,Math.abs(pixel[c]-expected));if(Math.abs(pixel[c]-expected)>1e-5)throw new AssertionError("Photon packed tint roundtrip");}
                    else for(int c=0;c<4;c++){if(!Float.isFinite(pixel[c]))throw new AssertionError("Nonfinite Photon water fog");results[enabled][tint*4+c]=pixel[c];}
                }
            }
            shader.free();
        }
        float changed=0;
        for(int c=0;c<4;c++){if(results[0][c]!=results[0][4+c]||results[0][c]!=results[0][8+c])throw new AssertionError("BIOME off must ignore tint");changed=Math.max(changed,Math.abs(results[1][c]-results[1][4+c]));}
        if(changed<1e-4)throw new AssertionError("BIOME on tint negative control missing");
        System.out.println("PHOTON_WATER_FUNCTION_PASS packedRoundtripMax="+maxRoundtrip+" biomeOffTintInvariant=true biomeOnMaxDifference="+changed+" layerDistance=8 fogOnly=true");
    }
    static void actualCorners() {
        String source=ShaderLoader.parse("voxy:lod/gl46/quads3.vert");
        if(!source.contains("void main() {")||!source.contains("(getQuadCornerPos(quad, cornerId));"))throw new AssertionError("Production vertex source changed");
        source=source.replace("void main() {","out vec4 capturedClip;\nvoid main() {")
                .replace("(getQuadCornerPos(quad, cornerId));","(getQuadCornerPos(quad, cornerId));\ncapturedClip=gl_Position;");
        // PATCHED skips ordinary lighting work, without replacing setupQuad/getQuadCornerPos geometry.
        source=source.replace("#version 460 core","#version 460 core\n#define PATCHED_SHADER\n");
        int vertex=glCreateShader(GL_VERTEX_SHADER);glShaderSource(vertex,source);glCompileShader(vertex);
        if(glGetShaderi(vertex,GL_COMPILE_STATUS)==0)throw new AssertionError(glGetShaderInfoLog(vertex));
        int program=glCreateProgram();glAttachShader(program,vertex);glTransformFeedbackVaryings(program,new CharSequence[]{"capturedClip"},GL_INTERLEAVED_ATTRIBS);
        glLinkProgram(program);if(glGetProgrami(program,GL_LINK_STATUS)==0)throw new AssertionError(glGetProgramInfoLog(program));glDeleteShader(vertex);glUseProgram(program);
        int[] buffers=new int[5];for(int i=0;i<5;i++)buffers[i]=glCreateBuffers();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER,1,buffers[0]);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,3,buffers[1]);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER,4,buffers[2]);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,5,buffers[3]);glBindBufferBase(GL_UNIFORM_BUFFER,0,buffers[4]);
        int[] model=new int[16];java.util.Arrays.fill(model,0,6,0xF0F0);model[7]=-1;glNamedBufferData(buffers[1],model,GL_STATIC_DRAW);glNamedBufferData(buffers[2],new int[]{-1},GL_STATIC_DRAW);
        int feedback=glCreateBuffers(),vao=glCreateVertexArrays();glNamedBufferData(feedback,64,GL_STREAM_READ);glBindBufferBase(GL_TRANSFORM_FEEDBACK_BUFFER,0,feedback);glBindVertexArray(vao);
        double maxError=0;int cases=0;boolean[][] slots=new boolean[3][4];
        for(int lod=0;lod<=4;lod++)for(int face=0;face<6;face++)for(int[] size:new int[][]{{1,1},{3,5},{16,16}})for(boolean project:new boolean[]{false,true}) {
            int sx=-3,sy=-2,sz=-5,scale=1<<lod;
            int a=(lod<<28)|((sy&255)<<20)|((sz>>>4)&0xFFFFF),b=((sx&0xFFFFFF)<<4)|((sz&15)<<28);
            glNamedBufferData(buffers[3],new int[]{a,b},GL_STATIC_DRAW);
            long quad=face|((long)(size[0]-1)<<3)|((long)(size[1]-1)<<7)|(3L<<21)|(4L<<16)|(5L<<11);
            glNamedBufferData(buffers[0],new long[]{quad},GL_STATIC_DRAW);
            var matrix=project?new Matrix4f().scaling(.0005f,.0007f,.0009f).translate(2,-3,4):new Matrix4f();
            var inverse=new Matrix4f(matrix).invert();float[] scene=new float[24];matrix.get(scene);glNamedBufferData(buffers[4],scene,GL_STREAM_DRAW);
            glEnable(GL_RASTERIZER_DISCARD);glBeginTransformFeedback(GL_POINTS);glDrawArraysInstancedBaseInstance(GL_POINTS,0,4,1,0);glEndTransformFeedback();glDisable(GL_RASTERIZER_DISCARD);
            float[] captured=new float[16];glGetNamedBufferSubData(feedback,0,captured);
            int axis=face>>1;
            for(int corner=0;corner<4;corner++) {
                double u=(corner>>1)&1,v=corner&1;
                double du=-.00005+(size[0]+.00005)*u,dv=-.00005+(size[1]+.00005)*v,n=face&1;
                double[] local=switch(axis) {case 0 -> new double[]{3+du,4+n,5+dv};case 1 -> new double[]{3+du,4+dv,5+n};default -> new double[]{3+n,4+du,5+dv};};
                double[] expected={(sx*32+local[0])*scale,(sy*32+local[1])*scale,(sz*32+local[2])*scale};
                var actual=inverse.transform(new Vector4f(captured[corner*4],captured[corner*4+1],captured[corner*4+2],captured[corner*4+3]));actual.div(actual.w);
                float[] xyz={actual.x,actual.y,actual.z};
                for(int c=0;c<3;c++){double error=Math.abs(xyz[c]-expected[c]);maxError=Math.max(maxError,error);if(error>.001)throw new AssertionError("Actual vertex corner mismatch face="+face+" lod="+lod+" corner="+corner);}
                // Canonical sidecar slot: low/low, low/high, high/low, high/high in actual axis plane XZ/XY/YZ.
                slots[axis][corner]=true;
            }
            cases++;
        }
        for(boolean[] axis:slots)for(boolean slot:axis)if(!slot)throw new AssertionError("Uncovered corner mapping");
        glBindBufferBase(GL_TRANSFORM_FEEDBACK_BUFFER,0,0);for(int binding:new int[]{1,3,4,5})glBindBufferBase(GL_SHADER_STORAGE_BUFFER,binding,0);glBindBufferBase(GL_UNIFORM_BUFFER,0,0);
        for(int buffer:buffers)glDeleteBuffers(buffer);glDeleteBuffers(feedback);glDeleteVertexArrays(vao);glDeleteProgram(program);
        System.out.println("ACTUAL_VERTEX_CORNERS_PASS cases="+cases+" sixFace lod0..4 negativeSection dimensions1/3x5/16 maxWorldError="+maxError+" axisPlanes=XZ,XY,YZ binarySlots=0,1,2,3");
    }
    static void jointDraw(int framebuffer,int texture,int indirect,int indices,int vao,int sidecar,int atlas,int models) {
        String vertex=ShaderLoader.parse("voxy:lod/gl46/quads3.vert");
        String declarations="""
            layout(binding=6,std430)readonly buffer TintSidecar{uvec4 tintSidecar[];};
            layout(binding=7,std430)readonly buffer TintMetadata{uvec4 tintMetadata[];};
            layout(location=10)out vec3 waterTint;layout(location=11)flat out uint waterValid;
            """;
        vertex=vertex.replace("void main() {",declarations+"\nvoid main() {")
                .replace("interData = quad.attributeData;","interData = quad.attributeData;\n interData.y=0xffffffffu;interData.w=0u;\n uvec4 meta=tintMetadata[gl_BaseInstance];uvec4 rgba=tintSidecar[meta.x+(uint(gl_VertexID)>>2)-meta.y];waterTint=unpackUnorm4x8(rgba[cornerId]).rgb;waterValid=(rgba.x>>24)&(rgba.y>>24)&(rgba.z>>24)&(rgba.w>>24);");
        int[] buffers=new int[4];for(int i=0;i<4;i++)buffers[i]=glCreateBuffers();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER,1,buffers[0]);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,5,buffers[1]);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER,6,sidecar);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,7,buffers[2]);glBindBufferBase(GL_UNIFORM_BUFFER,0,buffers[3]);
        glNamedBufferData(buffers[1],new int[]{1<<28,0,1<<28,0},GL_STATIC_DRAW);
        glNamedBufferData(buffers[2],new int[]{0,5,0,0,2,13,0,0},GL_STATIC_DRAW);
        glBindBuffer(GL_DRAW_INDIRECT_BUFFER,indirect);
        glNamedBufferData(indices,new int[]{1,2,0,1,3,2,5,6,4,5,7,6},GL_STATIC_DRAW);glBindVertexArray(vao);glProvokingVertex(GL_FIRST_VERTEX_CONVENTION);
        glBindFramebuffer(GL_FRAMEBUFFER,framebuffer);glViewport(0,0,36,9);glBindTextureUnit(0,atlas);glBindSampler(0,0);
        int cases=0;double maxError=0;
        for(int face=0;face<6;face++)for(boolean patched:new boolean[]{false,true}) {
            // Both vertex modes avoid ordinary vertex-light interpolation; fragment path remains real ordinary/patched.
            String geometry=vertex.replace("#version 460 core","#version 460 core\n#define PATCHED_SHADER\n");
            String fragment=ShaderLoader.parse("voxy:lod/gl46/quads.frag");
            fragment=fragment.replace("#version 460 core","#version 460 core\n#define TRANSLUCENT\n"+(patched?"#define PATCHED_SHADER\n":"")+"#define UP_FACE_TINT 1.0\n#define DOWN_FACE_TINT 1.0\n#define X_AXIS_FACE_TINT 1.0\n#define Z_AXIS_FACE_TINT 1.0\n#define NO_SHADE_FACE_TINT 1.0\n");
            fragment=fragment.replace("layout(location = 0) in flat uvec4 interData;","layout(location=10)in vec3 waterTint;layout(location=11)flat in uint waterValid;\nlayout(location = 0) in flat uvec4 interData;")
                    .replace("colour *= uint2vec4RGBA(interData.z).yzwx;","colour *= waterValid==255u?vec4(waterTint,1):uint2vec4RGBA(interData.z).yzwx;")
                    .replace("tint = uint2vec4RGBA(interData.z).yzwx;","tint = waterValid==255u?vec4(waterTint,1):uint2vec4RGBA(interData.z).yzwx;");
            if(patched)fragment=fragment.replace("void voxy_emitFragment(VoxyFragmentParameters parameters);","layout(location=0)out vec4 actual;void voxy_emitFragment(VoxyFragmentParameters p){actual=p.sampledColour*p.tinting;}");
            var shader=Shader.make().addSource(ShaderType.VERTEX,geometry).addSource(ShaderType.FRAGMENT,fragment).compile();
            shader.bind();glUniform1f(glGetUniformLocation(shader.id(),"distantRadiusSquared"),-1);
            int axis=face>>1;
            // Map actual face plane XZ/XY/YZ to screen tiles; collapse only its fixed normal coordinate.
            float[] m=new float[24];m[15]=1;m[12]=-1;m[13]=-1;
            if(axis==0){m[0]=.25f;m[9]=1;}else if(axis==1){m[0]=.25f;m[5]=1;}else{m[4]=.25f;m[9]=1;}
            glNamedBufferData(buffers[3],m,GL_STREAM_DRAW);
            long[] quads=new long[15];
            for(int tile=0;tile<4;tile++) {
                int start=tile<2?5:13;int local=tile&1;
                long position=axis==2?((long)tile<<16):((long)tile<<21);
                quads[start+local]=face|position;
            }
            glNamedBufferData(buffers[0],quads,GL_STATIC_DRAW);
            for(int tintMode:new int[]{0,1,2})for(boolean gray:new boolean[]{false,true}) {
                int[] model=new int[16];java.util.Arrays.fill(model,0,6,0xF0F0|(tintMode<<24));model[7]=-1;
                glNamedBufferData(models,model,GL_STREAM_DRAW);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,3,models);
                float[] texel=gray?new float[]{.5f,.5f,.5f,.35f}:new float[]{.2f,.4f,.6f,.35f};glTextureSubImage2D(atlas,0,0,0,1,1,GL_RGBA,GL_FLOAT,texel);
                float[] first=draw(indirect,texture,false),second=draw(indirect,texture,true);
                if(!java.util.Arrays.equals(first,second))throw new AssertionError("Joint production draw order changed image");
                for(int tile=0;tile<4;tile++)for(int y=0;y<9;y++)for(int x=0;x<9;x++)for(int c=0;c<4;c++) {
                    boolean tint=tintMode==2||(tintMode==1&&gray);double u=(x+.5)/9,v=(y+.5)/9;
                    // epsilon expands low edge by 0.00005, shifting the interpolated logical mask slightly.
                    u=(u+.00005)/1.00005;v=(v+.00005)/1.00005;
                    double multiplier=c==3?1:tile==0?(c==0?u:c==1?v:0):tile==1?1:tile==2?(c==1?1:0):1-Math.abs(1-u-v);
                    double expected=texel[c]*(tint?multiplier:1);
                    double error=Math.abs(first[(y*36+tile*9+x)*4+c]-expected);maxError=Math.max(maxError,error);
                    if(error>1e-4)throw new AssertionError("Joint actual vertex/sidecar/fragment mismatch face="+face+" tile="+tile+" channel="+c+" mode="+tintMode+" actual="+first[(y*36+tile*9+x)*4+c]+" expected="+expected+" glError="+glGetError());
                }
                cases++;
            }
            shader.free();
        }
        for(int buffer:buffers)glDeleteBuffers(buffer);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,6,0);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,7,0);
        System.out.println("JOINT_GEOMETRY_TINT_FRAGMENT_PASS cases="+cases+" sixFace realVertex/sidecar/realFragment ordinary/patched sorting alpha doTint max="+maxError+" PhotonCallbackUnverified");
    }
    static float[] draw(int indirect,int texture,boolean reverse) {
        // Elements: count, instance count, first index, base vertex, base instance.
        int[] order=reverse?new int[]{1,0}:new int[]{0,1};
        int[] commands=new int[10];
        for(int i=0;i<2;i++) {
            int section=order[i];
            int start=section==0?5:13;
            commands[i*5]=12;commands[i*5+1]=1;commands[i*5+2]=0;
            commands[i*5+3]=start*4;commands[i*5+4]=section;
        }
        glNamedBufferData(indirect,commands,GL_STREAM_DRAW);
        glClearBufferfv(GL_COLOR,0,new float[]{0,0,0,0});
        glMultiDrawElementsIndirect(GL_TRIANGLES,GL_UNSIGNED_INT,0L,2,0);
        float[] pixels=new float[36*9*4];
        glGetTextureImage(texture,0,GL_RGBA,GL_FLOAT,pixels);
        return pixels;
    }
    public static void main(String[] args) throws Exception {
        if(!GLFW.glfwInit())throw new AssertionError("GLFW");
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE,GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR,4);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR,6);
        long window=GLFW.glfwCreateWindow(36,9,"Water tint sidecar prototype",0,0);
        if(window==0)throw new AssertionError("GL context");
        GLFW.glfwMakeContextCurrent(window);GL.createCapabilities();
        System.out.println(glGetString(GL_RENDERER)+" / "+glGetString(GL_VERSION));
        int vertex=shader(GL_VERTEX_SHADER,"water-tint.vert"),fragment=shader(GL_FRAGMENT_SHADER,"water-tint.frag");
        int program=glCreateProgram();glAttachShader(program,vertex);glAttachShader(program,fragment);glLinkProgram(program);
        if(glGetProgrami(program,GL_LINK_STATUS)==0)throw new AssertionError(glGetProgramInfoLog(program));
        glDeleteShader(vertex);glDeleteShader(fragment);glUseProgram(program);
        // Section 0: gradient + nonwater. Section 1: constant green + saddle counterexample.
        int[] colours={rgba(0,0,0),rgba(0,255,0),rgba(255,0,0),rgba(255,255,0),
                0,0,0,0,
                rgba(0,255,0),rgba(0,255,0),rgba(0,255,0),rgba(0,255,0),
                rgba(0,0,0),rgba(255,255,255),rgba(255,255,255),rgba(0,0,0)};
        int colourBuffer=glCreateBuffers(),metadata=glCreateBuffers(),indices=glCreateBuffers(),indirect=glCreateBuffers();
        glNamedBufferData(colourBuffer,colours,GL_STATIC_DRAW);
        glNamedBufferData(metadata,new int[]{0,5,0,0,2,13,2,0},GL_STATIC_DRAW);
        glNamedBufferData(indices,new int[]{0,1,2,0,2,3,4,5,6,4,6,7},GL_STATIC_DRAW);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER,0,colourBuffer);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,1,metadata);
        int vao=glCreateVertexArrays();glVertexArrayElementBuffer(vao,indices);glBindVertexArray(vao);
        glBindBuffer(GL_DRAW_INDIRECT_BUFFER,indirect);
        int texture=glCreateTextures(GL_TEXTURE_2D);glTextureStorage2D(texture,1,GL_RGBA32F,36,9);
        int framebuffer=glCreateFramebuffers();glNamedFramebufferTexture(framebuffer,GL_COLOR_ATTACHMENT0,texture,0);
        glNamedFramebufferDrawBuffer(framebuffer,GL_COLOR_ATTACHMENT0);
        if(glCheckNamedFramebufferStatus(framebuffer,GL_FRAMEBUFFER)!=GL_FRAMEBUFFER_COMPLETE)throw new AssertionError("FBO");
        glBindFramebuffer(GL_FRAMEBUFFER,framebuffer);glViewport(0,0,36,9);
        glDisable(GL_DEPTH_TEST);glDisable(GL_BLEND);glDisable(GL_CULL_FACE);glDisable(GL_DITHER);
        float[] before=draw(indirect,texture,false),after=draw(indirect,texture,true);
        if(!java.util.Arrays.equals(before,after))throw new AssertionError("draw sorting changed original section/quad addressing");
        double maxError=0;
        for(int tile=0;tile<4;tile++)for(int y=0;y<9;y++)for(int x=0;x<9;x++) {
            double u=(x+.5)/9,v=(y+.5)/9;
            double[] expected=switch(tile) {
                case 0 -> new double[]{u,v,0,.35};
                case 1 -> new double[]{.2,.4,.6,.35};
                case 2 -> new double[]{0,1,0,.35};
                default -> new double[]{Math.abs(u-v),Math.abs(u-v),Math.abs(u-v),.35};
            };
            for(int channel=0;channel<4;channel++) {
                double error=Math.abs(before[(y*36+tile*9+x)*4+channel]-expected[channel]);
                maxError=Math.max(maxError,error);
                if(error>1e-5)throw new AssertionError("triangle reference mismatch tile="+tile+" x="+x+" y="+y+" channel="+channel);
            }
        }
        float center=before[(4*36+4)*4];
        if(Math.abs(center-.5)>1e-5)throw new AssertionError("smooth interpolation missing");
        float saddleCenter=before[(4*36+31)*4];
        if(Math.abs(saddleCenter)>1e-5)throw new AssertionError("saddle triangle diagonal mismatch");
        String productionVertex="#version 460 core\nlayout(location=0)out flat uvec4 interData;layout(location=2)out flat uint distantLevel;layout(location=3)out vec2 distantXZ;layout(location=1)out vec2 uv;layout(location=10)out vec3 waterTint;uniform uint tintMode;void main(){vec2 p=vec2[](vec2(0,0),vec2(1,0),vec2(1,1),vec2(0,1))[gl_VertexID];gl_Position=vec4(p*2-1,.5,1);interData=uvec4(tintMode<<2,0xffffffffu,0xff0000ffu,0);distantLevel=1u;distantXZ=vec2(0);uv=p*.99;waterTint=vec3(p,.25);}";
        int atlas=glCreateTextures(GL_TEXTURE_2D);glTextureStorage2D(atlas,1,GL_RGBA32F,1,1);
        glTextureParameteri(atlas,GL_TEXTURE_MIN_FILTER,GL_NEAREST);glTextureParameteri(atlas,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
        int models=glCreateBuffers();glNamedBufferData(models,new int[16],GL_STATIC_DRAW);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,3,models);
        int actualCases=0;
        for(boolean patched:new boolean[]{false,true}) {
            var builder=Shader.make().define("TRANSLUCENT")
                    .defineIf("PATCHED_SHADER",patched).define("UP_FACE_TINT",1f).define("DOWN_FACE_TINT",1f)
                    .define("X_AXIS_FACE_TINT",1f).define("Z_AXIS_FACE_TINT",1f).define("NO_SHADE_FACE_TINT",1f)
                    .addSource(ShaderType.VERTEX,productionVertex)
                    .add(ShaderType.FRAGMENT,"voxy:lod/gl46/quads.frag")
                    .replace("layout(location = 0) in flat uvec4 interData;","layout(location = 10) in vec3 waterTint;\nlayout(location = 0) in flat uvec4 interData;")
                    .replace("colour *= uint2vec4RGBA(interData.z).yzwx;","colour *= vec4(waterTint,1.0);")
                    .replace("tint = uint2vec4RGBA(interData.z).yzwx;","tint = vec4(waterTint,1.0);");
            if(patched)builder.replace("void voxy_emitFragment(VoxyFragmentParameters parameters);",
                    "layout(location=0)out vec4 actual;void voxy_emitFragment(VoxyFragmentParameters p){actual=p.sampledColour*p.tinting;}");
            var actual=builder.compile();actual.bind();glUniform1f(glGetUniformLocation(actual.id(),"distantRadiusSquared"),-1);
            glBindTextureUnit(0,atlas);glBindSampler(0,0);glViewport(0,0,36,9);
            for(int tintMode:new int[]{0,1,2})for(boolean gray:new boolean[]{false,true}) {
                float[] texel=gray?new float[]{.5f,.5f,.5f,.35f}:new float[]{.2f,.4f,.6f,.35f};
                glTextureSubImage2D(atlas,0,0,0,1,1,GL_RGBA,GL_FLOAT,texel);
                glUniform1ui(glGetUniformLocation(actual.id(),"tintMode"),tintMode);glDrawArrays(GL_TRIANGLE_FAN,0,4);
                float[] pixels=new float[36*9*4];glGetTextureImage(texture,0,GL_RGBA,GL_FLOAT,pixels);
                for(int y=0;y<9;y++)for(int x=0;x<36;x++)for(int channel=0;channel<4;channel++) {
                    boolean tint=tintMode==2||(tintMode==1&&gray);
                    float multiplier=channel==0?(x+.5f)/36:channel==1?(y+.5f)/9:channel==2?.25f:1;
                    float expected=texel[channel]*(tint?multiplier:1);
                    if(Math.abs(pixels[(y*36+x)*4+channel]-expected)>1e-5)throw new AssertionError("Actual fragment tint/alpha differs");
                }
                actualCases++;
            }
            actual.free();
        }
        jointDraw(framebuffer,texture,indirect,indices,vao,colourBuffer,atlas,models);
        if(System.getenv("PHOTON_ROOT")!=null)photonWaterFunctions(framebuffer,texture,vao);
        glDeleteTextures(atlas);glDeleteBuffers(models);
        glBindFramebuffer(GL_FRAMEBUFFER,0);glBindVertexArray(0);glUseProgram(0);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER,0,0);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,1,0);
        glBindBuffer(GL_DRAW_INDIRECT_BUFFER,0);
        glDeleteFramebuffers(framebuffer);glDeleteTextures(texture);glDeleteVertexArrays(vao);
        for(int buffer:new int[]{colourBuffer,metadata,indices,indirect})glDeleteBuffers(buffer);
        glDeleteProgram(program);
        actualCorners();
        int error=glGetError();if(error!=GL_NO_ERROR)throw new AssertionError("GL error "+error);
        GLFW.glfwDestroyWindow(window);GLFW.glfwTerminate();
        System.out.println("PASS 16B RGBA8 quad sidecar; real multi-draw baseInstance/originalQuadStart; reversed draw order identical");
        System.out.println("PASS smooth water/nonwater fallback/material alpha; triangle reference max error="+maxError);
        System.out.println("LIMIT saddle center triangle="+saddleCenter+" bilinear=0.5; full production geometry/Photon callback unverified");
        System.out.println("ACTUAL_FRAGMENT_PASS cases="+actualCases+" ordinary/patched doTint partial/always/off alpha; Photon callback still unverified");
    }
}
