import me.cortex.voxy.client.core.gl.shader.Shader;
import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.client.core.gl.GlVertexArray;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.joml.Matrix4f;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.lwjgl.opengl.GL46C.*;

/** Executes the real shadow caster vertex/fragment with controlled curvature injection only in this tool. */
public final class CurvatureCasterPrototype {
    // One finite low-sun scene. Uses actual packed shadow shader and actual Photon receiver function.
    static void farMountain(Shader caster,String photonReceiver,int[] buffers,int fbo,int index,int vao,int receiverFbo,int output)throws Exception {
        final int size=512;
        var light=new Matrix4f().ortho(-180,180,-80,80,1,1400)
                .lookAt(728,100,8,128,0,8,0,1,0);
        float[] scene=new float[24];light.get(scene);glNamedBufferData(buffers[4],scene,GL_DYNAMIC_DRAW);
        // L0 section (8,1,0): actual quad decoder puts a y+ upper face at world y=33,x=256..272.
        glNamedBufferData(buffers[1],new int[]{1<<20,8<<4,0,0,0,0,0,0},GL_STATIC_DRAW);
        long[] units=new long[256];int[] unitIndices=new int[256*6];int[] corners={0,1,2,2,1,3};
        for(int z=0;z<16;z++)for(int x=0;x<16;x++) {
            int i=z*16+x;units[i]=1L|((long)x<<21)|((long)z<<11);
            for(int c=0;c<6;c++)unitIndices[i*6+c]=i*4+corners[c];
        }
        glNamedBufferData(index,unitIndices,GL_STATIC_DRAW);
        int[] maps=new int[3];float[][] depths=new float[3][size*size];
        for(int mode=0;mode<3;mode++) {
            maps[mode]=glCreateTextures(GL_TEXTURE_2D);glTextureStorage2D(maps[mode],1,GL_DEPTH_COMPONENT32F,size,size);
            glTextureParameteri(maps[mode],GL_TEXTURE_MIN_FILTER,GL_NEAREST);glTextureParameteri(maps[mode],GL_TEXTURE_MAG_FILTER,GL_NEAREST);
            glTextureParameteri(maps[mode],GL_TEXTURE_COMPARE_MODE,GL_NONE);
            glNamedFramebufferTexture(fbo,GL_DEPTH_ATTACHMENT,maps[mode],0);glBindFramebuffer(GL_FRAMEBUFFER,fbo);glViewport(0,0,size,size);
            glClearTexImage(maps[mode],0,GL_DEPTH_COMPONENT,GL_FLOAT,new float[]{1});glEnable(GL_DEPTH_TEST);glDepthFunc(GL_LESS);
            caster.bind();glUniform1i(0,0);glUniform1f(1,mode==0?0:1f/8192);glUniform1f(2,64);
            glBindVertexArray(vao);glNamedBufferData(buffers[0],mode==2?new long[]{1L|(15L<<3)|(15L<<7)}:units,GL_STATIC_DRAW);
            if(mode==2)glDrawArraysInstancedBaseInstance(GL_TRIANGLE_STRIP,0,4,1,0);
            else glDrawElementsInstancedBaseVertexBaseInstance(GL_TRIANGLES,unitIndices.length,GL_UNSIGNED_INT,0,1,0,0);
            glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT);glGetTextureImage(maps[mode],0,GL_DEPTH_COMPONENT,GL_FLOAT,depths[mode]);
            int covered=0;for(float value:depths[mode])if(value<1)covered++;
            if(covered==0)throw new AssertionError("Far section packed fixture empty");
        }
        var sample=Shader.make()
                .addSource(ShaderType.VERTEX,"#version 460 core\nvoid main(){vec2 p=vec2[](vec2(0,0),vec2(1,0),vec2(1,1),vec2(0,1))[gl_VertexID];gl_Position=vec4(p*2-1,0,1);}")
                .addSource(ShaderType.FRAGMENT,"#version 460 core\n#define NOXY\n#define NOXY_TERRAIN_SHADOWS\n#define LOD_SHADOW\n#define SHADOW\n#define WORLD_OVERWORLD\n#define LOD_SHADOW_BLEND_WIDTH 32.0\n#define LOD_SHADOW_DEBUG 0\n"+photonReceiver
                        +"\nuniform vec3 receiverPoint;uniform float curveInverse;layout(location=0)out float result;void main(){vec3 p=receiverPoint;float d=max(length(p.xz)-64.0,0.0);p.y-=d*d*curveInverse;result=sample_lod_shadow(vx_lod_shadow_tex,vx_lod_shadow_matrix,vx_lod_shadow_params,p,vec3(0,1,0),16.0);}")
                .compile();
        sample.bind();glUniformMatrix4fv(glGetUniformLocation(sample.id(),"vx_lod_shadow_matrix"),false,light.get(new float[16]));
        glUniform3f(glGetUniformLocation(sample.id(),"vx_lod_shadow_params"),1,360,699.5f);
        glUniform1i(glGetUniformLocation(sample.id(),"vx_lod_shadow_tex"),0);
        glBindFramebuffer(GL_FRAMEBUFFER,receiverFbo);glViewport(0,0,1,1);glDisable(GL_DEPTH_TEST);glBindVertexArray(GlVertexArray.STATIC_VAO);glBindSampler(0,0);
        int flatCasterDifferences=0,flatReceiverDifferences=0,greedyDifferences=0,shadowed=0,lit=0;float maxError=0;
        // Four consumers per fixed platform point: correct, flat caster, flat receiver, greedy curved caster.
        for(int x=0;x<=160;x++)for(int z:new int[]{4,8,12}) {
            float[] visibility=new float[4];
            for(int mode=0;mode<4;mode++) {
                int map=mode==1?0:mode==3?2:1;float inverse=mode==2?0:1f/8192;
                glBindTextureUnit(0,maps[map]);glUniform3f(glGetUniformLocation(sample.id(),"receiverPoint"),x,0,z);
                glUniform1f(glGetUniformLocation(sample.id(),"curveInverse"),inverse);
                glDrawArrays(GL_TRIANGLE_FAN,0,4);float[] pixel=new float[1];glGetTextureImage(output,0,GL_RED,GL_FLOAT,pixel);visibility[mode]=pixel[0];
                float d=Math.max((float)Math.hypot(x,z)-64,0);
                var clip=light.transform(new org.joml.Vector4f(x,-d*d*inverse,z,1));
                float sx=clip.x*.5f+.5f,sy=clip.y*.5f+.5f,sz=clip.z*.5f+.5f;
                float expected=1;
                if(sx>=0&&sx<=1&&sy>=0&&sy<=1&&sz>=0&&sz<=1) {
                    // Actual Photon surface branch, with no BIAS/SLOPE/FILTER defines: nearest, inclusive step.
                    int px=Math.max(0,Math.min(size-1,(int)Math.floor(sx*size)));
                    int py=Math.max(0,Math.min(size-1,(int)Math.floor(sy*size)));
                    expected=depths[map][py*size+px]>=sz?1:0;
                }
                maxError=Math.max(maxError,Math.abs(pixel[0]-expected));
                if(pixel[0]!=expected)throw new AssertionError("Far Photon CPU comparison mode="+mode+" point="+x+","+z);
            }
            if(visibility[0]==0)shadowed++;else lit++;
            if(visibility[0]!=visibility[1])flatCasterDifferences++;
            if(visibility[0]!=visibility[2])flatReceiverDifferences++;
            if(visibility[0]!=visibility[3])greedyDifferences++;
        }
        if(shadowed==0||lit==0||flatCasterDifferences==0||flatReceiverDifferences==0)throw new AssertionError("Far negative controls missing "+shadowed+"/"+lit+"/"+flatCasterDifferences+"/"+flatReceiverDifferences);
        sample.free();glBindTextureUnit(0,0);for(int map:maps)glDeleteTextures(map);
        System.out.println("FAR_MOUNTAIN_PLATFORM_PASS receivers=483 correctShadowed="+shadowed+" lit="+lit+" flatCasterDiff="+flatCasterDifferences+" flatReceiverDiff="+flatReceiverDifferences+" greedyDiff="+greedyDifferences+" photonCpuMax="+maxError);
    }
    public static void main(String[] args)throws Exception {
        if(!GLFW.glfwInit())throw new AssertionError("GLFW");
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE,GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR,4);GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR,6);
        long window=GLFW.glfwCreateWindow(32,32,"Curved caster",0,0);
        if(window==0)throw new AssertionError("GL context");GLFW.glfwMakeContextCurrent(window);GL.createCapabilities();
        String bend="vec3 bendPoint(vec3 p){vec3 q=p-cameraSubPos;float d=max(length(q.xz)-protectedRadius,0.0);p.y-=d*d*inverseRadius;return p;}\n";
        var shader=Shader.make()
                .add(ShaderType.VERTEX,"voxy:shadow/depth.vert")
                .add(ShaderType.FRAGMENT,"voxy:shadow/depth.frag")
                .replace("void main() {","layout(location=1)uniform float inverseRadius;layout(location=2)uniform float protectedRadius;\n"+bend+"void main() {")
                .replace("MVP * vec4(shadow_point, 1)","MVP * vec4(bendPoint(shadow_point), 1)")
                .compile();
        // Horizontal upper face at y=1, spanning x/z=0..16; production packed quad/model/section data.
        int[] buffers=new int[5];for(int i=0;i<buffers.length;i++)buffers[i]=glCreateBuffers();
        long quad=1L|(15L<<3)|(15L<<7);
        glNamedBufferData(buffers[0],new long[]{quad},GL_STATIC_DRAW);
        glNamedBufferData(buffers[1],new int[8],GL_STATIC_DRAW);
        int[] model=new int[16];java.util.Arrays.fill(model,0,6,0xF0F0);model[7]=-1;
        glNamedBufferData(buffers[2],model,GL_STATIC_DRAW);
        glNamedBufferData(buffers[3],new int[]{-1},GL_STATIC_DRAW);
        var matrix=new Matrix4f().ortho(0,16,-16,0,-64,64).rotateX((float)Math.PI/2);
        float[] uniform=new float[24];matrix.get(uniform);
        glNamedBufferData(buffers[4],uniform,GL_DYNAMIC_DRAW);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER,1,buffers[0]);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,2,buffers[1]);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER,3,buffers[2]);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,4,buffers[3]);
        glBindBufferBase(GL_UNIFORM_BUFFER,0,buffers[4]);
        int depth=glCreateTextures(GL_TEXTURE_2D);glTextureStorage2D(depth,1,GL_DEPTH_COMPONENT32F,32,32);
        int fbo=glCreateFramebuffers();glNamedFramebufferTexture(fbo,GL_DEPTH_ATTACHMENT,depth,0);
        glNamedFramebufferDrawBuffer(fbo,GL_NONE);glNamedFramebufferReadBuffer(fbo,GL_NONE);
        glBindFramebuffer(GL_FRAMEBUFFER,fbo);glViewport(0,0,32,32);glBindVertexArray(GlVertexArray.STATIC_VAO);
        glDisable(GL_CULL_FACE);glEnable(GL_DEPTH_TEST);glDepthFunc(GL_ALWAYS);shader.bind();glUniform1i(0,0);glUniform1f(2,0);
        float[][] result=new float[2][32*32];
        for(int mode=0;mode<2;mode++) {
            glClearTexImage(depth,0,GL_DEPTH_COMPONENT,GL_FLOAT,new float[]{1});
            glUniform1f(1,mode==0?0:1f/128);
            glDrawArraysInstancedBaseInstance(GL_TRIANGLE_STRIP,0,4,1,0);
            glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT);glGetTextureImage(depth,0,GL_DEPTH_COMPONENT,GL_FLOAT,result[mode]);
        }
        int changed=0,covered=0;
        for(int i=0;i<result[0].length;i++)if(result[0][i]<1) {covered++;if(Math.abs(result[0][i]-result[1][i])>1e-5)changed++;}
        if(covered==0||changed==0)throw new AssertionError("Caster did not bend: "+covered+"/"+changed);
        Path photon=Path.of(System.getenv("PHOTON_ROOT"));
        String receiver=Files.readString(photon.resolve("shaders/include/lighting/shadows/lod.glsl"))
                .replace("#include \"/include/misc/noxy_compat.glsl\"",Files.readString(photon.resolve("shaders/include/misc/noxy_compat.glsl")));
        var sample=Shader.make()
                .addSource(ShaderType.VERTEX,"#version 460 core\nvoid main(){vec2 p=vec2[](vec2(0,0),vec2(1,0),vec2(1,1),vec2(0,1))[gl_VertexID];gl_Position=vec4(p*2-1,0,1);}")
                .addSource(ShaderType.FRAGMENT,"#version 460 core\n#define NOXY\n#define NOXY_TERRAIN_SHADOWS\n#define LOD_SHADOW\n#define SHADOW\n#define WORLD_OVERWORLD\n#define LOD_SHADOW_BLEND_WIDTH 32.0\n#define LOD_SHADOW_DEBUG 0\n"+receiver
                        +"\nuniform float receiverInverseRadius;uniform float receiverY;layout(location=0)out float result;void main(){vec3 p=vec3(8,receiverY,8);float d=length(p.xz);p.y-=d*d*receiverInverseRadius;result=sample_lod_shadow(vx_lod_shadow_tex,vx_lod_shadow_matrix,vx_lod_shadow_params,p,vec3(0),16.0);}")
                .compile();
        int output=glCreateTextures(GL_TEXTURE_2D);glTextureStorage2D(output,1,GL_R32F,1,1);
        int receiverFbo=glCreateFramebuffers();glNamedFramebufferTexture(receiverFbo,GL_COLOR_ATTACHMENT0,output,0);
        glTextureParameteri(depth,GL_TEXTURE_MIN_FILTER,GL_NEAREST);glTextureParameteri(depth,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
        glTextureParameteri(depth,GL_TEXTURE_COMPARE_MODE,GL_NONE);glTextureParameteri(depth,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);glTextureParameteri(depth,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
        sample.bind();glUniformMatrix4fv(glGetUniformLocation(sample.id(),"vx_lod_shadow_matrix"),false,matrix.get(new float[16]));
        glUniform3f(glGetUniformLocation(sample.id(),"vx_lod_shadow_params"),.5f,32,64);
        glUniform1f(glGetUniformLocation(sample.id(),"receiverY"),.5f);
        glBindFramebuffer(GL_FRAMEBUFFER,receiverFbo);glViewport(0,0,1,1);glDisable(GL_DEPTH_TEST);
        glBindTextureUnit(0,depth);glBindSampler(0,0);
        float[] visibility=new float[2];int receiverChanges=0;float maxReceiverError=0;
        for(int y=-16;y<=16;y++)for(int mode=0;mode<2;mode++) {
            glUniform1f(glGetUniformLocation(sample.id(),"receiverY"),y/4f);
            glUniform1f(glGetUniformLocation(sample.id(),"receiverInverseRadius"),mode==0?0:1f/128);
            glDrawArrays(GL_TRIANGLE_FAN,0,4);float[] pixel=new float[1];glReadPixels(0,0,1,1,GL_RED,GL_FLOAT,pixel);visibility[mode]=pixel[0];
            var clip=matrix.transform(new org.joml.Vector4f(8,y/4f-(mode==0?0:1),8,1));
            float reference=clip.z*.5f+.5f-.0625f/128;
            float expected=0;for(int py=15;py<=16;py++)for(int px=15;px<=16;px++)expected+=result[1][py*32+px]>=reference?.25f:0;
            maxReceiverError=Math.max(maxReceiverError,Math.abs(pixel[0]-expected));
            if(Math.abs(pixel[0]-expected)>1e-5)throw new AssertionError("Photon receiver CPU comparison differs "+pixel[0]+"/"+expected);
            if(mode==1&&visibility[0]!=visibility[1])receiverChanges++;
        }
        if(receiverChanges==0)throw new AssertionError("Receiver curvature negative control did not change visibility");
        // Complete three-target reference: generate all three maps for one frozen snapshot before sampling.
        // Compare production greedy four-corner rasterization against an actual unit-quad reference.
        int[] maps=new int[3];float[][] unitMaps=new float[3][32*32];
        long[] unitQuads=new long[256];int[] unitIndices=new int[256*6];
        int[] corners={0,1,2,2,1,3};
        for(int z=0;z<16;z++)for(int x=0;x<16;x++) {
            int i=z*16+x;unitQuads[i]=1L|((long)x<<21)|((long)z<<11);
            for(int c=0;c<6;c++)unitIndices[i*6+c]=i*4+corners[c];
        }
        int index=glCreateBuffers(),vao=glCreateVertexArrays();glNamedBufferData(index,unitIndices,GL_STATIC_DRAW);glVertexArrayElementBuffer(vao,index);
        glNamedBufferData(buffers[0],unitQuads,GL_STATIC_DRAW);
        for(int cascade=0;cascade<3;cascade++) {
            maps[cascade]=glCreateTextures(GL_TEXTURE_2D);glTextureStorage2D(maps[cascade],1,GL_DEPTH_COMPONENT32F,32,32);
            glNamedFramebufferTexture(fbo,GL_DEPTH_ATTACHMENT,maps[cascade],0);glBindFramebuffer(GL_FRAMEBUFFER,fbo);glViewport(0,0,32,32);
            glClearTexImage(maps[cascade],0,GL_DEPTH_COMPONENT,GL_FLOAT,new float[]{1});glEnable(GL_DEPTH_TEST);glDepthFunc(GL_ALWAYS);
            shader.bind();glUniform1i(0,0);glUniform1f(1,1f/128);glUniform1f(2,0);glBindVertexArray(vao);
            glDrawElementsInstancedBaseVertexBaseInstance(GL_TRIANGLES,unitIndices.length,GL_UNSIGNED_INT,0,1,0,0);
            glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT);glGetTextureImage(maps[cascade],0,GL_DEPTH_COMPONENT,GL_FLOAT,unitMaps[cascade]);
        }
        if(!java.util.Arrays.equals(unitMaps[0],unitMaps[1])||!java.util.Arrays.equals(unitMaps[0],unitMaps[2]))throw new AssertionError("Three-map frozen snapshot differs");
        float maximumChord=0;
        for(int i=0;i<1024;i++)maximumChord=Math.max(maximumChord,Math.abs(unitMaps[0][i]-result[1][i])*128);
        if(maximumChord<.1)throw new AssertionError("Greedy triangle error negative control missing");
        // Repeat caster generation at a translated curve origin; receiver uses that frozen snapshot.
        glNamedBufferSubData(buffers[4],80,new float[]{8,0,0});
        glNamedFramebufferTexture(fbo,GL_DEPTH_ATTACHMENT,maps[0],0);glBindFramebuffer(GL_FRAMEBUFFER,fbo);glViewport(0,0,32,32);
        shader.bind();glUniform1i(0,0);glUniform1f(1,1f/128);glUniform1f(2,0);glBindVertexArray(vao);
        glEnable(GL_DEPTH_TEST);glDepthFunc(GL_ALWAYS);glClearTexImage(maps[0],0,GL_DEPTH_COMPONENT,GL_FLOAT,new float[]{1});
        glDrawElementsInstancedBaseVertexBaseInstance(GL_TRIANGLES,unitIndices.length,GL_UNSIGNED_INT,0,1,0,0);
        glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT);float[] moved=new float[1024];glGetTextureImage(maps[0],0,GL_DEPTH_COMPONENT,GL_FLOAT,moved);
        int movedPixels=0;for(int i=0;i<1024;i++)if(Math.abs(moved[i]-unitMaps[0][i])>1e-6)movedPixels++;
        if(movedPixels==0)throw new AssertionError("Curve origin movement did not alter caster map");
        farMountain(shader,receiver,buffers,fbo,index,vao,receiverFbo,output);
        for(int map:maps)glDeleteTextures(map);glDeleteBuffers(index);glDeleteVertexArrays(vao);
        sample.free();glDeleteTextures(output);glDeleteFramebuffers(receiverFbo);
        for(int buffer:buffers)glDeleteBuffers(buffer);glDeleteTextures(depth);glDeleteFramebuffers(fbo);shader.free();
        if(glGetError()!=GL_NO_ERROR)throw new AssertionError("GL error");
        GLFW.glfwDestroyWindow(window);GLFW.glfwTerminate();
        System.out.println("CURVATURE_CASTER_PASS actual shadow shaders covered="+covered+" changed="+changed);
        System.out.println("PHOTON_RECEIVER_PROBE changed="+receiverChanges+"/33 cpuMaxError="+maxReceiverError);
        System.out.println("THREE_TARGET_REFERENCE_PASS same snapshot maps; greedyVsUnitMaxBlocks="+maximumChord);
        System.out.println("MOVED_CURVE_ORIGIN_PASS changedPixels="+movedPixels);
        System.out.println("NOT_VALIDATED real cascade ranges, moving snapshot history, original mask partition, patch integration");
    }
}
