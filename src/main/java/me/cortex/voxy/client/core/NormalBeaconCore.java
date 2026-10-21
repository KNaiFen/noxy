package me.cortex.voxy.client.core;

import me.cortex.voxy.client.core.beacon.SeenBeacons;
import me.cortex.voxy.client.core.gl.shader.Shader;
import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.post.FullscreenBlit;
import me.cortex.voxy.client.core.rendering.util.DepthFramebuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.blockentity.BeaconRenderer;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;
import java.nio.ByteBuffer;
import static org.lwjgl.opengl.GL45C.*;

/** Experimental conventional core, drawn after native block entities and before LOD translucency. */
final class NormalBeaconCore {
    private final Shader shader;
    private final FullscreenBlit merge;
    private final DepthFramebuffer depth = new DepthFramebuffer(GL_DEPTH_COMPONENT32F);
    private final int sampler=glCreateSamplers();
    private final GlBuffer descriptions=new GlBuffer(SeenBeacons.MAX_RECORDS*SeenBeacons.MAX_CAPTURE_SEGMENTS*32L,GL_DYNAMIC_STORAGE_BIT);
    private final ByteBuffer staging=MemoryUtil.memAlloc(SeenBeacons.MAX_CAPTURE_SEGMENTS*32);
    private final SeenBeacons.Entry[] published=new SeenBeacons.Entry[SeenBeacons.MAX_RECORDS], selected=new SeenBeacons.Entry[32];
    private final long[] versions=new long[SeenBeacons.MAX_RECORDS];
    private final float[] benefits=new float[32], tops=new float[SeenBeacons.MAX_RECORDS], matrix=new float[16];
    private final Matrix4f transform=new Matrix4f();
    long draws;
    boolean rendered;
    void beginFrame(){rendered=false;}
    int depthTexture(){return rendered?depth.getDepthTex().id:0;}
    NormalBeaconCore(RenderProperties properties) {
        shader=Shader.make().apply(properties::apply).add(ShaderType.VERTEX,"voxy:beacon/core.vert").add(ShaderType.FRAGMENT,"voxy:beacon/core.frag").compile();
        merge=new FullscreenBlit(properties,"voxy:objects/merge_depth.frag");
        glSamplerParameteri(sampler,GL_TEXTURE_MIN_FILTER,GL_NEAREST);glSamplerParameteri(sampler,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
        glSamplerParameteri(sampler,GL_TEXTURE_WRAP_S,GL_REPEAT);glSamplerParameteri(sampler,GL_TEXTURE_WRAP_T,GL_REPEAT);
    }
    void render(Viewport<?> view,int colour,int terrain,int source,int snapshot,float partial) {
        int count=0;
        for(int slot=0;slot<SeenBeacons.MAX_RECORDS;slot++) {
            var owner=SeenBeacons.observation(slot);
            if(owner==null){published[slot]=null;continue;}
            if(published[slot]!=owner||versions[slot]!=owner.version) {
                staging.clear();float bottom=0;
                for(int i=0;i<owner.segments.size();i++) {
                    var segment=owner.segments.get(i);float top=bottom+(i==owner.segments.size()-1?1024:segment.height());
                    staging.putFloat(bottom).putFloat(top).putLong(0).putFloat(segment.red()).putFloat(segment.green()).putFloat(segment.blue()).putFloat(0);bottom=top;
                }
                if(staging.position()!=0){staging.flip();glNamedBufferSubData(descriptions.id,(long)slot*SeenBeacons.MAX_CAPTURE_SEGMENTS*32,staging);}
                tops[slot]=bottom;published[slot]=owner;versions[slot]=owner.version;
            }
            if(owner.segments.isEmpty()||SeenBeacons.nativeOwner(owner))continue;
            float x=(float)(owner.pos.getX()+.5-view.cameraX),y=(float)(owner.pos.getY()-view.cameraY),z=(float)(owner.pos.getZ()+.5-view.cameraZ),top=tops[slot];
            if(!view.frustum.testAab(x-.2f,y,z-.2f,x+.2f,y+top,z+.2f))continue;
            float nearestY=Math.max(y,Math.min(0,y+top));
            float benefit=top/(x*x+nearestY*nearestY+z*z+1);
            int index=count;while(index>0&&benefit>benefits[index-1])index--;
            if(index==32)continue;
            for(int i=Math.min(count,31);i>index;i--){selected[i]=selected[i-1];benefits[i]=benefits[i-1];}
            selected[index]=owner;benefits[index]=benefit;count=Math.min(32,count+1);
        }
        SeenBeacons.renderedCounts(count);rendered=false;if(count==0)return;
        rendered=true;
        depth.resize(view.width,view.height);glNamedFramebufferTexture(depth.framebuffer.id,GL_COLOR_ATTACHMENT0,colour,0);depth.framebuffer.verify();depth.clear(1);
        glBindFramebuffer(GL_FRAMEBUFFER,depth.framebuffer.id);glDisable(GL_STENCIL_TEST);glEnable(GL_BLEND);glBlendFuncSeparate(GL_SRC_ALPHA,GL_ONE_MINUS_SRC_ALPHA,GL_ONE,GL_ONE_MINUS_SRC_ALPHA);glDisable(GL_CULL_FACE);glEnable(GL_DEPTH_TEST);glDepthFunc(GL_LESS);glDepthMask(true);
        shader.bind();glBindVertexArray(me.cortex.voxy.client.core.gl.GlVertexArray.STATIC_VAO);
        glBindTextureUnit(0,Minecraft.getInstance().getTextureManager().getTexture(BeaconRenderer.BEAM_LOCATION).getId());glBindSampler(0,sampler);
        glBindTextureUnit(1,source);glBindTextureUnit(2,terrain);glBindTextureUnit(3,snapshot);for(int i=1;i<4;i++)glBindSampler(i,0);
        glUniformMatrix4fv(4,false,transform.set(view.vanillaProjection).invert().get(matrix));glUniformMatrix4fv(8,false,transform.set(view.projection).invert().get(matrix));
        glUniform2f(12,view.width,view.height);
        boolean zeroToOne=glGetInteger(GL_CLIP_DEPTH_MODE)==GL_ZERO_TO_ONE;glUniform2f(16,zeroToOne?1:2,zeroToOne?0:-1);
        float tick=Math.floorMod(Minecraft.getInstance().level.getGameTime(),40)+partial;glUniform2f(13,(float)Math.toRadians(tick*2.25-45),-tick*.2f);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER,8,descriptions.id);
        for(int index=0;index<count;index++) {
            var owner=selected[index];
            glUniformMatrix4fv(0,false,transform.set(view.projection).mul(view.modelView).translate((float)(owner.pos.getX()+.5-view.cameraX),(float)(owner.pos.getY()-view.cameraY),(float)(owner.pos.getZ()+.5-view.cameraZ)).get(matrix));
            glUniform1ui(14,owner.slot*SeenBeacons.MAX_CAPTURE_SEGMENTS);glDrawArraysInstanced(GL_TRIANGLES,0,24,owner.segments.size());draws++;
        }
        for(int i=0;i<4;i++){glBindTextureUnit(i,0);glBindSampler(i,0);}
        glDisable(GL_BLEND);
        glBindFramebuffer(GL_FRAMEBUFFER,0);
    }
    void merge(int framebuffer) {
        if(!rendered)return;
        glBindFramebuffer(GL_FRAMEBUFFER,framebuffer);glDisable(GL_STENCIL_TEST);glEnable(GL_DEPTH_TEST);glDepthFunc(GL_LEQUAL);glColorMask(false,false,false,false);
        merge.bind();glBindTextureUnit(0,depth.getDepthTex().id);glBindSampler(0,0);merge.blit();glColorMask(true,true,true,true);
    }
    void free(){shader.free();merge.delete();depth.free();descriptions.free();MemoryUtil.memFree(staging);glDeleteSamplers(sampler);}
}
