package me.cortex.voxy.client.core;

import me.cortex.voxy.client.core.beacon.SeenBeacons;
import me.cortex.voxy.client.core.gl.shader.Shader;
import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.post.FullscreenBlit;
import me.cortex.voxy.client.core.rendering.util.DepthFramebuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.blockentity.BeaconRenderer;
import org.joml.Matrix4f;
import java.util.Comparator;
import static org.lwjgl.opengl.GL45C.*;

/** Experimental conventional core, drawn after native block entities and before LOD translucency. */
final class NormalBeaconCore {
    private final Shader shader;
    private final FullscreenBlit merge;
    private final DepthFramebuffer depth = new DepthFramebuffer(GL_DEPTH_COMPONENT32F);
    private final int sampler=glCreateSamplers();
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
        var owners=SeenBeacons.distant().stream().sorted(Comparator.comparingDouble(e->e.pos.distToCenterSqr(view.cameraX,view.cameraY,view.cameraZ))).limit(32).toList();
        rendered=false;if(owners.isEmpty())return;
        rendered=true;
        depth.resize(view.width,view.height);glNamedFramebufferTexture(depth.framebuffer.id,GL_COLOR_ATTACHMENT0,colour,0);depth.framebuffer.verify();depth.clear(1);
        glBindFramebuffer(GL_FRAMEBUFFER,depth.framebuffer.id);glDisable(GL_STENCIL_TEST);glDisable(GL_BLEND);glDisable(GL_CULL_FACE);glEnable(GL_DEPTH_TEST);glDepthFunc(GL_LEQUAL);glDepthMask(true);
        shader.bind();glBindVertexArray(me.cortex.voxy.client.core.gl.GlVertexArray.STATIC_VAO);
        glBindTextureUnit(0,Minecraft.getInstance().getTextureManager().getTexture(BeaconRenderer.BEAM_LOCATION).getId());glBindSampler(0,sampler);
        glBindTextureUnit(1,source);glBindTextureUnit(2,terrain);glBindTextureUnit(3,snapshot);for(int i=1;i<4;i++)glBindSampler(i,0);
        glUniformMatrix4fv(4,false,new Matrix4f(view.vanillaProjection).invert().get(new float[16]));glUniformMatrix4fv(8,false,new Matrix4f(view.projection).invert().get(new float[16]));
        glUniform2f(12,view.width,view.height);
        float tick=Math.floorMod(Minecraft.getInstance().level.getGameTime(),40)+partial;glUniform2f(13,(float)Math.toRadians(tick*2.25-45),-tick*.2f);
        for(var owner:owners) {
            if(owner.segments.size()>16)continue;
            glUniformMatrix4fv(0,false,new Matrix4f(view.projection).mul(view.modelView).translate((float)(owner.pos.getX()+.5-view.cameraX),(float)(owner.pos.getY()-view.cameraY),(float)(owner.pos.getZ()+.5-view.cameraZ)).get(new float[16]));
            float bottom=0;
            for(int i=0;i<owner.segments.size();i++) {
                var segment=owner.segments.get(i);float height=i==owner.segments.size()-1?1024:segment.height();
                glUniform2f(14,bottom,bottom+height);glUniform3f(15,segment.red(),segment.green(),segment.blue());glDrawArrays(GL_TRIANGLES,0,24);draws++;bottom+=height;
            }
        }
        for(int i=0;i<4;i++){glBindTextureUnit(i,0);glBindSampler(i,0);}
        glBindFramebuffer(GL_FRAMEBUFFER,0);
    }
    void merge(int framebuffer) {
        if(!rendered)return;
        glBindFramebuffer(GL_FRAMEBUFFER,framebuffer);glDisable(GL_STENCIL_TEST);glEnable(GL_DEPTH_TEST);glDepthFunc(GL_LEQUAL);glColorMask(false,false,false,false);
        merge.bind();glBindTextureUnit(0,depth.getDepthTex().id);glBindSampler(0,0);merge.blit();glColorMask(true,true,true,true);
    }
    void free(){shader.free();merge.delete();depth.free();glDeleteSamplers(sampler);}
}
