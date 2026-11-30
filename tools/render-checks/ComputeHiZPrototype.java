import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.gl.GlVertexArray;
import me.cortex.voxy.client.core.gl.shader.Shader;
import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.client.core.rendering.util.HiZBuffer;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import static org.lwjgl.opengl.GL46C.*;

/** Real raster initial shader + isolated compute reduction; deliberately not a production backend. */
public final class ComputeHiZPrototype {
    static int compute;
    static long[] times(Runnable operation,int samples) {
        int[] queries=new int[samples];
        for(int i=0;i<samples;i++) {
            queries[i]=glGenQueries();glBeginQuery(GL_TIME_ELAPSED,queries[i]);
            operation.run();glEndQuery(GL_TIME_ELAPSED);
        }
        long[] results=new long[samples];
        // Offline measurement only: collect after the entire query batch was submitted.
        for(int i=0;i<samples;i++) { results[i]=glGetQueryObjectui64(queries[i],GL_QUERY_RESULT);glDeleteQueries(queries[i]); }
        Arrays.sort(results);return results;
    }
    static int levels(int width, int height) {
        return Math.max(1, 31-Integer.numberOfLeadingZeros(Math.max(width,height)));
    }
    static int texture(int width,int height) {
        int texture=glCreateTextures(GL_TEXTURE_2D);
        glTextureStorage2D(texture,levels(width,height),GL_R32F,width,height);
        glTextureParameteri(texture,GL_TEXTURE_MIN_FILTER,GL_NEAREST_MIPMAP_NEAREST);
        glTextureParameteri(texture,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
        glTextureParameteri(texture,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);
        glTextureParameteri(texture,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
        return texture;
    }
    static void build(Shader initial,int framebuffer,int source,int target,int width,int height,boolean reverse) {
        glNamedFramebufferTexture(framebuffer,GL_COLOR_ATTACHMENT0,target,0);
        glBindFramebuffer(GL_FRAMEBUFFER,framebuffer);
        glViewport(0,0,width,height);
        glDisable(GL_DEPTH_TEST);
        initial.bind();
        glBindVertexArray(GlVertexArray.STATIC_VAO);
        glBindTextureUnit(0,source);glBindSampler(0,0);
        glDrawArrays(GL_TRIANGLE_FAN,0,4);
        glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT|GL_SHADER_IMAGE_ACCESS_BARRIER_BIT);
        glUseProgram(compute);glUniform1i(0,reverse?1:0);
        for(int level=1;level<levels(width,height);level++) {
            int w=Math.max(1,width>>level),h=Math.max(1,height>>level);
            glBindImageTexture(0,target,level-1,false,0,GL_READ_ONLY,GL_R32F);
            glBindImageTexture(1,target,level,false,0,GL_WRITE_ONLY,GL_R32F);
            glDispatchCompute((w+7)/8,(h+7)/8,1);
            glMemoryBarrier(GL_SHADER_IMAGE_ACCESS_BARRIER_BIT);
        }
        glMemoryBarrier(GL_TEXTURE_FETCH_BARRIER_BIT);
        glBindImageTexture(0,0,0,false,0,GL_READ_ONLY,GL_R32F);
        glBindImageTexture(1,0,0,false,0,GL_WRITE_ONLY,GL_R32F);
        glBindTextureUnit(0,0);glBindVertexArray(0);
        glBindFramebuffer(GL_FRAMEBUFFER,0);
    }
    static float[] read(int texture,int level,int width,int height,int format) {
        float[] values=new float[Math.max(1,width>>level)*Math.max(1,height>>level)];
        glGetTextureImage(texture,level,format,GL_FLOAT,values);
        return values;
    }
    static void verify(int source,int actual,int width,int height,boolean reverse) {
        float[] previous=read(actual,0,width,height,GL_RED);
        for(int level=0;level<levels(width,height);level++) {
            float[] result=read(actual,level,width,height,GL_RED);
            float[] reference=read(source,level,width,height,GL_DEPTH_COMPONENT);
            if(!Arrays.equals(result,reference)) throw new AssertionError("Raster differs level="+level);
            if(level>0) {
                int w=Math.max(1,width>>level),h=Math.max(1,height>>level);
                int pw=Math.max(1,width>>(level-1)),ph=Math.max(1,height>>(level-1));
                for(int y=0;y<h;y++)for(int x=0;x<w;x++) {
                    float value=reverse?1:0;
                    for(int dy=0;dy<2;dy++)for(int dx=0;dx<2;dx++) {
                        float sample=previous[Math.min(ph-1,y*2+dy)*pw+Math.min(pw-1,x*2+dx)];
                        value=reverse?Math.min(value,sample):Math.max(value,sample);
                    }
                    if(result[y*w+x]!=value)throw new AssertionError("CPU differs level="+level);
                }
            }
            previous=result;
        }
    }
    static long[] quantization(HiZBuffer raster,Shader initial,int framebuffer,int source,int target,int sw,int sh,boolean reverse,boolean preserveD24) {
        raster.buildMipChain(source,sw,sh);
        int width=Integer.highestOneBit(sw),height=Integer.highestOneBit(sh);
        build(initial,framebuffer,source,target,width,height,reverse);
        if(preserveD24) {
            // Copy exactly the production base-level D24 samples on GPU, then reduce in R32F.
            glNamedFramebufferTexture(framebuffer,GL_COLOR_ATTACHMENT0,target,0);
            glBindFramebuffer(GL_FRAMEBUFFER,framebuffer);glViewport(0,0,width,height);
            glBindTextureUnit(0,raster.getHizTextureId());glBindSampler(0,0);
            glUseProgram(copyProgram);glUniform1i(0,0);glBindVertexArray(GlVertexArray.STATIC_VAO);
            glDisable(GL_DEPTH_TEST);glDrawArrays(GL_TRIANGLE_FAN,0,4);
            glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT|GL_SHADER_IMAGE_ACCESS_BARRIER_BIT);
            glUseProgram(compute);glUniform1i(0,reverse?1:0);
            for(int level=1;level<levels(width,height);level++) {
                int w=Math.max(1,width>>level),h=Math.max(1,height>>level);
                glBindImageTexture(0,target,level-1,false,0,GL_READ_ONLY,GL_R32F);
                glBindImageTexture(1,target,level,false,0,GL_WRITE_ONLY,GL_R32F);
                glDispatchCompute((w+7)/8,(h+7)/8,1);glMemoryBarrier(GL_SHADER_IMAGE_ACCESS_BARRIER_BIT);
            }
            glMemoryBarrier(GL_TEXTURE_FETCH_BARRIER_BIT);
        }
        long changes=0,extraCulls=0;
        for(int level=0;level<levels(width,height);level++) {
            // Compare the actual sampler contract; D24 glGetTextureImage conversion can round differently.
            int sampled=texture(Math.max(1,width>>level),Math.max(1,height>>level));
            glNamedFramebufferTexture(framebuffer,GL_COLOR_ATTACHMENT0,sampled,0);
            glBindFramebuffer(GL_FRAMEBUFFER,framebuffer);glViewport(0,0,Math.max(1,width>>level),Math.max(1,height>>level));
            glBindTextureUnit(0,raster.getHizTextureId());glBindSampler(0,0);glUseProgram(copyProgram);
            glUniform1i(0,level);glBindVertexArray(GlVertexArray.STATIC_VAO);glDisable(GL_DEPTH_TEST);
            glDrawArrays(GL_TRIANGLE_FAN,0,4);glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT);
            float[] before=read(sampled,0,Math.max(1,width>>level),Math.max(1,height>>level),GL_RED);
            glDeleteTextures(sampled);
            float[] after=read(target,level,width,height,GL_RED);
            for(int i=0;i<before.length;i++) {
                // A receiver at the reference value detects a change in the inclusive depth decision.
                boolean baseline=reverse?before[i]>=before[i]:before[i]<=before[i];
                boolean candidate=reverse?after[i]>=before[i]:after[i]<=before[i];
                if(baseline!=candidate)changes++;
                if(before[i]!=after[i]) {
                    // Probe the boundary at the candidate value too: candidate culls, raster may retain.
                    boolean retainedByRaster=reverse?before[i]<after[i]:before[i]>after[i];
                    if(retainedByRaster)extraCulls++;
                }
            }
        }
        return new long[]{changes,extraCulls};
    }
    static int copyProgram;
    static int cullProgram;
    static void cullCompare(int raster,int candidate,int width,int height,int framebuffer) {
        int output=glCreateTextures(GL_TEXTURE_2D);glTextureStorage2D(output,1,GL_R32F,256,1);
        glNamedFramebufferTexture(framebuffer,GL_COLOR_ATTACHMENT0,output,0);glBindFramebuffer(GL_FRAMEBUFFER,framebuffer);
        glViewport(0,0,256,1);glDisable(GL_DEPTH_TEST);glUseProgram(cullProgram);
        glUniform1ui(glGetUniformLocation(cullProgram,"packedHizSize"),(width<<16)|height);
        glBindVertexArray(GlVertexArray.STATIC_VAO);glBindSampler(0,0);
        glBindTextureUnit(0,raster);glDrawArrays(GL_TRIANGLE_FAN,0,4);
        glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT);float[] before=new float[256];glGetTextureImage(output,0,GL_RED,GL_FLOAT,before);
        glBindTextureUnit(0,candidate);glDrawArrays(GL_TRIANGLE_FAN,0,4);
        glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT);float[] after=new float[256];glGetTextureImage(output,0,GL_RED,GL_FLOAT,after);
        if(!Arrays.equals(before,after))throw new AssertionError("Production HiZ cull decisions differ");
        glDeleteTextures(output);
    }
    static void buildD24(Shader initial,int depthFramebuffer,int base,int copyFramebuffer,int source,int target,int width,int height,boolean reverse) {
        glNamedFramebufferTexture(depthFramebuffer,GL_DEPTH_ATTACHMENT,base,0);
        glBindFramebuffer(GL_FRAMEBUFFER,depthFramebuffer);glViewport(0,0,width,height);
        glEnable(GL_DEPTH_TEST);glDepthFunc(GL_ALWAYS);glDepthMask(true);
        initial.bind();glUniform1i(0,0);glBindVertexArray(GlVertexArray.STATIC_VAO);
        glBindTextureUnit(0,source);glBindSampler(0,0);glDrawArrays(GL_TRIANGLE_FAN,0,4);
        glTextureBarrier();
        glNamedFramebufferTexture(copyFramebuffer,GL_COLOR_ATTACHMENT0,target,0);
        glBindFramebuffer(GL_FRAMEBUFFER,copyFramebuffer);glDisable(GL_DEPTH_TEST);
        glUseProgram(copyProgram);glUniform1i(0,0);glBindTextureUnit(0,base);
        glDrawArrays(GL_TRIANGLE_FAN,0,4);
        glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT|GL_SHADER_IMAGE_ACCESS_BARRIER_BIT);
        glUseProgram(compute);glUniform1i(0,reverse?1:0);
        for(int level=1;level<levels(width,height);level++) {
            int w=Math.max(1,width>>level),h=Math.max(1,height>>level);
            glBindImageTexture(0,target,level-1,false,0,GL_READ_ONLY,GL_R32F);
            glBindImageTexture(1,target,level,false,0,GL_WRITE_ONLY,GL_R32F);
            glDispatchCompute((w+7)/8,(h+7)/8,1);glMemoryBarrier(GL_SHADER_IMAGE_ACCESS_BARRIER_BIT);
        }
        glMemoryBarrier(GL_TEXTURE_FETCH_BARRIER_BIT);
    }
    static void buildD24WithExit(Shader initial,int depthFramebuffer,int base,int copyFramebuffer,int source,int target,int width,int height,boolean reverse,int sourceWidth,int sourceHeight) {
        int framebuffer=glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        buildD24(initial,depthFramebuffer,base,copyFramebuffer,source,target,width,height,reverse);
        glDepthFunc(reverse?GL_GEQUAL:GL_LEQUAL);glDisable(GL_DEPTH_TEST);
        glBindFramebuffer(GL_FRAMEBUFFER,framebuffer);glViewport(0,0,sourceWidth,sourceHeight);glBindVertexArray(0);
        glBindImageTexture(0,0,0,false,0,GL_READ_ONLY,GL_R32F);glBindImageTexture(1,0,0,false,0,GL_WRITE_ONLY,GL_R32F);
    }
    public static void main(String[] args)throws Exception {
        if(!GLFW.glfwInit())throw new AssertionError("GLFW");
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE,GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR,4);GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR,6);
        long window=GLFW.glfwCreateWindow(32,32,"Compute HiZ prototype",0,0);
        if(window==0)throw new AssertionError("GL context");
        GLFW.glfwMakeContextCurrent(window);GL.createCapabilities();
        System.out.println(glGetString(GL_RENDERER)+" / "+glGetString(GL_VERSION));
        int shader=glCreateShader(GL_COMPUTE_SHADER);
        glShaderSource(shader,Files.readString(RunRegression.projectPath("tools/render-checks/hiz-reduce.comp")));
        glCompileShader(shader);if(glGetShaderi(shader,GL_COMPILE_STATUS)==0)throw new AssertionError(glGetShaderInfoLog(shader));
        compute=glCreateProgram();glAttachShader(compute,shader);glLinkProgram(compute);
        if(glGetProgrami(compute,GL_LINK_STATUS)==0)throw new AssertionError(glGetProgramInfoLog(compute));
        glDeleteShader(shader);
        int vertex=glCreateShader(GL_VERTEX_SHADER),fragment=glCreateShader(GL_FRAGMENT_SHADER);
        glShaderSource(vertex,"#version 450\nvoid main(){vec2 p=vec2[](vec2(0,0),vec2(1,0),vec2(1,1),vec2(0,1))[gl_VertexID];gl_Position=vec4(p*2-1,0,1);}");
        glShaderSource(fragment,"#version 450\nlayout(binding=0)uniform sampler2D sourceDepth;layout(location=0)uniform int level;layout(location=0)out float result;void main(){result=texelFetch(sourceDepth,ivec2(gl_FragCoord.xy),level).r;}");
        glCompileShader(vertex);glCompileShader(fragment);
        copyProgram=glCreateProgram();glAttachShader(copyProgram,vertex);glAttachShader(copyProgram,fragment);glLinkProgram(copyProgram);
        if(glGetProgrami(copyProgram,GL_LINK_STATUS)==0)throw new AssertionError(glGetProgramInfoLog(copyProgram));
        glDeleteShader(vertex);glDeleteShader(fragment);
        int framebuffer=glCreateFramebuffers(),cases=0;
        for(boolean reverse:new boolean[]{false,true}) {
            var properties=new RenderProperties(true,reverse,false);
            var raster=new HiZBuffer(properties,GL_DEPTH_COMPONENT32F);
            var initial=Shader.make().apply(properties::apply).define("OUTPUT_COLOUR")
                    .add(ShaderType.VERTEX,"voxy:hiz/blit.vsh").add(ShaderType.FRAGMENT,"voxy:hiz/blit.fsh").compile();
            for(int[] size:new int[][]{{1,1},{2,2},{3,5},{1,8},{8,1},{17,9},{256,128},{1920,1080},{2560,1440},{2,2}}) for(boolean empty:new boolean[]{false,true}) {
                int w=Integer.highestOneBit(size[0]),h=Integer.highestOneBit(size[1]);
                int source=HiZCheck.source(size[0],size[1],reverse),target=texture(w,h);
                glTextureParameteri(source,GL_TEXTURE_MIN_FILTER,GL_NEAREST);
                glTextureParameteri(source,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
                glTextureParameteri(source,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);
                glTextureParameteri(source,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
                if(empty)glClearTexImage(source,0,GL_DEPTH_COMPONENT,GL_FLOAT,new float[]{reverse?0:1});
                raster.buildMipChain(source,size[0],size[1]);
                build(initial,framebuffer,source,target,w,h,reverse);
                verify(raster.getHizTextureId(),target,w,h,reverse);cases++;
                glDeleteTextures(target);glDeleteTextures(source);
            }
            initial.free();raster.free();
        }
        if(Boolean.getBoolean("hiz.benchmark")) {
            var properties=new RenderProperties(true,false,false);
            var raster=new HiZBuffer(properties,GL_DEPTH_COMPONENT32F);
            var initial=Shader.make().apply(properties::apply).define("OUTPUT_COLOUR")
                    .add(ShaderType.VERTEX,"voxy:hiz/blit.vsh").add(ShaderType.FRAGMENT,"voxy:hiz/blit.fsh").compile();
            int source=HiZCheck.source(1920,1080,false),target=texture(1024,1024);
            glTextureParameteri(source,GL_TEXTURE_MIN_FILTER,GL_NEAREST);glTextureParameteri(source,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
            glTextureParameteri(source,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);glTextureParameteri(source,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
            Runnable rasterRun=()->raster.buildMipChain(source,1920,1080);
            Runnable computeRun=()->build(initial,framebuffer,source,target,1024,1024,false);
            // Freeze method before collecting candidate data: 60 warmups, ABBA, 120 samples/block, 3 rounds.
            for(int i=0;i<60;i++) { rasterRun.run();computeRun.run(); }
            for(int round=0;round<3;round++)for(int block=0;block<4;block++) {
                boolean useCompute=block==1||block==2;
                long[] result=times(useCompute?computeRun:rasterRun,120);
                System.out.println("GPU_BENCH round="+round+" block="+block+" backend="+(useCompute?"compute":"raster")
                        +" p50ns="+result[60]+" p95ns="+result[114]);
            }
            initial.free();raster.free();glDeleteTextures(source);glDeleteTextures(target);
        }
        long changedDecisions=0,extraCulls=0,preservedChanges=0,preservedCulls=0;
        for(boolean reverse:new boolean[]{false,true}) {
            var properties=new RenderProperties(true,reverse,false);
            var raster=new HiZBuffer(properties,GL_DEPTH24_STENCIL8);
            var initial=Shader.make().apply(properties::apply).define("OUTPUT_COLOUR")
                    .add(ShaderType.VERTEX,"voxy:hiz/blit.vsh").add(ShaderType.FRAGMENT,"voxy:hiz/blit.fsh").compile();
            int source=HiZCheck.source(17,9,reverse),target=texture(16,8);
            glTextureParameteri(source,GL_TEXTURE_MIN_FILTER,GL_NEAREST);glTextureParameteri(source,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
            glTextureParameteri(source,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);glTextureParameteri(source,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
            long[] differences=quantization(raster,initial,framebuffer,source,target,17,9,reverse,false);
            changedDecisions+=differences[0];extraCulls+=differences[1];
            differences=quantization(raster,initial,framebuffer,source,target,17,9,reverse,true);
            preservedChanges+=differences[0];preservedCulls+=differences[1];
            initial.free();raster.free();glDeleteTextures(source);glDeleteTextures(target);
        }
        System.out.println("D24_BOUNDARY_DECISION_CHANGES="+changedDecisions+" extraCulls="+extraCulls+" (zero required before production)");
        System.out.println("D24_PRESERVED_BASE changes="+preservedChanges+" extraCulls="+preservedCulls+" (GPU base copy)");
        int depthFramebuffer=glCreateFramebuffers();
        glNamedFramebufferDrawBuffer(depthFramebuffer,GL_NONE);glNamedFramebufferReadBuffer(depthFramebuffer,GL_NONE);
        for(boolean reverse:new boolean[]{false,true}) {
            var properties=new RenderProperties(true,reverse,false);
            var raster=new HiZBuffer(properties,GL_DEPTH24_STENCIL8);
            var initial=Shader.make().apply(properties::apply).add(ShaderType.VERTEX,"voxy:hiz/blit.vsh")
                    .add(ShaderType.FRAGMENT,"voxy:hiz/blit.fsh").compile();
            String screenspace=Files.readString(RunRegression.projectPath("src/main/resources/assets/voxy/shaders/lod/hierarchical/screenspace.glsl"));
            String cull=screenspace.substring(screenspace.indexOf("bool isCulledByHiz()"),screenspace.indexOf("//Returns if we should decend"));
            int cv=glCreateShader(GL_VERTEX_SHADER),cf=glCreateShader(GL_FRAGMENT_SHADER);
            glShaderSource(cv,"#version 450\nvoid main(){vec2 p=vec2[](vec2(0,0),vec2(1,0),vec2(1,1),vec2(0,1))[gl_VertexID];gl_Position=vec4(p*2-1,0,1);}");
            glShaderSource(cf,"#version 450\n"+(reverse?"#define REDUCTION min\n#define NEAR 1.0\n#define USE_REVERSE_Z\n#define DEPTH_SCALAR_COMPARE_EQUAL(a,b) ((a)>=(b))\n":"#define REDUCTION max\n#define NEAR 0.0\n#define DEPTH_SCALAR_COMPARE_EQUAL(a,b) ((a)<=(b))\n")
                    +"layout(binding=0)uniform sampler2D hizDepthSampler;uniform uint packedHizSize;vec3 _minBB,_maxBB;layout(location=0)out float result;\n"+cull
                    +"\nvoid main(){uint i=uint(gl_FragCoord.x);vec2 lo=vec2(i%16u,i/16u)/20.0;vec2 hi=min(lo+vec2(float(i%7u+1u)/20.0),vec2(.999));float z=float((i*31u)%997u)/997.0;_minBB=vec3(lo,z);_maxBB=vec3(hi,z);result=isCulledByHiz()?1.0:0.0;}");
            glCompileShader(cv);glCompileShader(cf);cullProgram=glCreateProgram();glAttachShader(cullProgram,cv);glAttachShader(cullProgram,cf);glLinkProgram(cullProgram);
            if(glGetProgrami(cullProgram,GL_LINK_STATUS)==0)throw new AssertionError(glGetShaderInfoLog(cf)+glGetProgramInfoLog(cullProgram));
            glDeleteShader(cv);glDeleteShader(cf);
            for(int[] size:new int[][]{{1,1},{2,2},{1,8},{8,1},{17,9},{1920,1080},{2560,1440}}) {
                int w=Integer.highestOneBit(size[0]),h=Integer.highestOneBit(size[1]);
                int source=HiZCheck.source(size[0],size[1],reverse),target=texture(w,h),base=glCreateTextures(GL_TEXTURE_2D);
                glTextureStorage2D(base,1,GL_DEPTH24_STENCIL8,w,h);
                for(int tex:new int[]{source,base}) {
                    glTextureParameteri(tex,GL_TEXTURE_MIN_FILTER,GL_NEAREST);glTextureParameteri(tex,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
                    glTextureParameteri(tex,GL_TEXTURE_COMPARE_MODE,GL_NONE);
                    glTextureParameteri(tex,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);glTextureParameteri(tex,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
                }
                raster.buildMipChain(source,size[0],size[1]);
                glBindFramebuffer(GL_FRAMEBUFFER,framebuffer);
                buildD24WithExit(initial,depthFramebuffer,base,framebuffer,source,target,w,h,reverse,size[0],size[1]);
                int[] viewport=new int[4];glGetIntegerv(GL_VIEWPORT,viewport);
                if(glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING)!=framebuffer||!Arrays.equals(viewport,new int[]{0,0,size[0],size[1]})
                        ||glGetInteger(GL_VERTEX_ARRAY_BINDING)!=0||glIsEnabled(GL_DEPTH_TEST)
                        ||glGetInteger(GL_DEPTH_FUNC)!=(reverse?GL_GEQUAL:GL_LEQUAL))throw new AssertionError("HiZ exit state differs");
                cullCompare(raster.getHizTextureId(),target,w,h,framebuffer);
                for(int level=0;level<levels(w,h);level++) {
                    int lw=Math.max(1,w>>level),lh=Math.max(1,h>>level),sampled=texture(lw,lh);
                    glNamedFramebufferTexture(framebuffer,GL_COLOR_ATTACHMENT0,sampled,0);glBindFramebuffer(GL_FRAMEBUFFER,framebuffer);
                    glViewport(0,0,lw,lh);glDisable(GL_DEPTH_TEST);glUseProgram(copyProgram);glUniform1i(0,level);
                    glBindTextureUnit(0,raster.getHizTextureId());glBindSampler(0,0);glBindVertexArray(GlVertexArray.STATIC_VAO);
                    glDrawArrays(GL_TRIANGLE_FAN,0,4);glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT);
                    if(!Arrays.equals(read(sampled,0,lw,lh,GL_RED),read(target,level,w,h,GL_RED)))
                        throw new AssertionError("Minimal D24 sampler mismatch level="+level);
                    glDeleteTextures(sampled);
                }
                if(Boolean.getBoolean("hiz.benchmark")&&!reverse&&size[0]==1920) {
                    Runnable a=()->raster.buildMipChain(source,size[0],size[1]);
                    Runnable b=()->buildD24(initial,depthFramebuffer,base,framebuffer,source,target,w,h,false);
                    for(int i=0;i<60;i++){a.run();b.run();}
                    for(int round=0;round<3;round++)for(int block=0;block<4;block++) {
                        boolean useCompute=block==1||block==2;long[] result=times(useCompute?b:a,120);
                        System.out.println("D24_GPU_BENCH round="+round+" block="+block+" backend="+(useCompute?"compute":"raster")
                                +" p50ns="+result[60]+" p95ns="+result[114]);
                    }
                }
                glDeleteTextures(source);glDeleteTextures(target);glDeleteTextures(base);
            }
            initial.free();raster.free();
            glDeleteProgram(cullProgram);
        }
        glDeleteFramebuffers(depthFramebuffer);
        System.out.println("D24_MINIMAL_BASE_PASS cases=14 all sampler mip bits");
        System.out.println("PRODUCTION_HIZ_CULL_PASS decisions=3584 (actual isCulledByHiz source; bounded screen boxes)");
        glDeleteFramebuffers(framebuffer);glDeleteProgram(compute);glDeleteProgram(copyProgram);
        if(glGetError()!=GL_NO_ERROR)throw new AssertionError("GL error");
        GLFW.glfwDestroyWindow(window);GLFW.glfwTerminate();
        System.out.println("COMPUTE_HIZ_PROTOTYPE_PASS cases="+cases+" all mip bits raster/CPU, forward/reverse, narrow, resize");
        System.out.println("NOT_VALIDATED full traversal, end-to-end performance");
    }
}
