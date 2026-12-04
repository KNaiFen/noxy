package me.cortex.voxy.client.core;

import me.cortex.voxy.client.core.beacon.SeenBeacons;
import me.cortex.voxy.client.core.gl.shader.Shader;
import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.client.core.gl.shader.ShaderLoader;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.post.FullscreenBlit;
import me.cortex.voxy.client.core.rendering.util.DepthFramebuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.blockentity.BeaconRenderer;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import static org.lwjgl.opengl.GL45C.*;

/** Experimental conventional core, drawn after native block entities and before LOD translucency. */
final class NormalBeaconCore {
    private final Shader shader;
    private final FullscreenBlit merge;
    private final FullscreenBlit sourceBridge;
    private final boolean patched;
    private final me.cortex.voxy.client.iris.IrisShaderPatch.WorldCurvature curvature;
    private final DepthFramebuffer depth;
    private final int sampler;
    private final GlBuffer descriptions;
    private final ByteBuffer staging;
    private final SeenBeacons.Entry[] published=new SeenBeacons.Entry[SeenBeacons.MAX_RECORDS], selected=new SeenBeacons.Entry[32];
    private final long[] versions=new long[SeenBeacons.MAX_RECORDS];
    private final float[] benefits=new float[32], tops=new float[SeenBeacons.MAX_RECORDS], matrix=new float[16];
    private final Matrix4f transform=new Matrix4f(), projectionView=new Matrix4f();
    private int colourAttachment;
    long draws;
    boolean rendered;
    void beginFrame(){rendered=false;}
    int depthTexture(){return rendered?depth.getDepthTex().id:0;}
    NormalBeaconCore(RenderProperties properties) { this(properties,null); }
    NormalBeaconCore(RenderProperties properties,IrisVoxyRenderPipeline pipeline) {
        this.patched=pipeline!=null;
        this.curvature=pipeline==null?me.cortex.voxy.client.iris.IrisShaderPatch.WorldCurvature.OFF:pipeline.worldCurvature();
        var rollback=new ArrayDeque<Runnable>();
        try {
            depth=new DepthFramebuffer(GL_DEPTH_COMPONENT32F);
            rollback.push(depth::free);
            sampler=glCreateSamplers();
            rollback.push(()->glDeleteSamplers(sampler));
            descriptions=new GlBuffer(SeenBeacons.MAX_RECORDS*SeenBeacons.MAX_CAPTURE_SEGMENTS*32L,GL_DYNAMIC_STORAGE_BIT);
            rollback.push(descriptions::free);
            staging=MemoryUtil.memAlloc(SeenBeacons.MAX_CAPTURE_SEGMENTS*32);
            rollback.push(()->MemoryUtil.memFree(staging));
            String taa=pipeline==null?null:pipeline.taaFunction("objectTaaShift");
            String vertex=ShaderLoader.parse("voxy:beacon/core.vert")+(taa==null?"":"\n"+taa);
            String fragment=ShaderLoader.parse("voxy:beacon/core.frag");
            shader=Shader.make().apply(properties::apply).defineIf("OBJECT_PATCH",pipeline!=null).defineIf("OBJECT_TAA",taa!=null)
                    .defineIf("BEACON_CURVATURE",this.curvature.enabled())
                    .addSource(ShaderType.VERTEX,vertex).addSource(ShaderType.FRAGMENT,pipeline==null?fragment:pipeline.patchObjectShader(fragment)).compile();
            rollback.push(shader::free);
            merge=new FullscreenBlit(properties,"voxy:objects/merge_depth.frag");
            rollback.push(merge::delete);
            sourceBridge=pipeline==null?null:new FullscreenBlit(properties,"voxy:objects/source_depth.frag",b->b.defineIf("OBJECT_TAA",taa!=null)
                    .addSource(ShaderType.FRAGMENT,ShaderLoader.parse("voxy:objects/source_depth.frag")+(taa==null?"":"\n"+taa)));
            if(sourceBridge!=null)rollback.push(sourceBridge::delete);
            glSamplerParameteri(sampler,GL_TEXTURE_MIN_FILTER,GL_NEAREST);glSamplerParameteri(sampler,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
            glSamplerParameteri(sampler,GL_TEXTURE_WRAP_S,GL_REPEAT);glSamplerParameteri(sampler,GL_TEXTURE_WRAP_T,GL_REPEAT);
        } catch (RuntimeException | Error failure) {
            while(!rollback.isEmpty()) {
                try {rollback.pop().run();}
                catch(RuntimeException | Error cleanup){if(cleanup!=failure)failure.addSuppressed(cleanup);}
            }
            throw failure;
        }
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
            float low=y,high=y+top;
            if(this.curvature.enabled()){
                double near=Math.max(0,Math.hypot(Math.max(Math.abs(x)-.2,0),Math.max(Math.abs(z)-.2,0))-this.curvature.protectedRadiusBlocks());
                double far=Math.max(0,Math.hypot(Math.abs(x)+.2,Math.abs(z)+.2)-this.curvature.protectedRadiusBlocks());
                low-=(float)(far*far*this.curvature.inverseTwoRadius());high-=(float)(near*near*this.curvature.inverseTwoRadius());
            }
            if(!view.frustum.testAab(x-.2f,low,z-.2f,x+.2f,high,z+.2f))continue;
            float nearestY=Math.max(low,Math.min(0,high));
            float benefit=top/(x*x+nearestY*nearestY+z*z+1);
            int index=count;while(index>0&&benefit>benefits[index-1])index--;
            if(index==32)continue;
            for(int i=Math.min(count,31);i>index;i--){selected[i]=selected[i-1];benefits[i]=benefits[i-1];}
            selected[index]=owner;benefits[index]=benefit;count=Math.min(32,count+1);
        }
        SeenBeacons.renderedCounts(count);rendered=false;if(count==0)return;
        rendered=true;
        boolean resized=depth.resize(view.width,view.height);
        if(resized||colourAttachment!=colour){glNamedFramebufferTexture(depth.framebuffer.id,GL_COLOR_ATTACHMENT0,colour,0);depth.framebuffer.verify();colourAttachment=colour;}
        depth.clear(1);
        glBindFramebuffer(GL_FRAMEBUFFER,depth.framebuffer.id);glDisable(GL_STENCIL_TEST);
        org.lwjgl.opengl.GL14C.glBlendEquation(org.lwjgl.opengl.GL14C.GL_FUNC_ADD);
        if(this.patched)glDisable(GL_BLEND);else {glEnable(GL_BLEND);glBlendFuncSeparate(GL_SRC_ALPHA,GL_ONE_MINUS_SRC_ALPHA,GL_ONE,GL_ONE_MINUS_SRC_ALPHA);}
        glDisable(GL_CULL_FACE);glEnable(GL_DEPTH_TEST);glDepthFunc(GL_LESS);glDepthMask(true);
        shader.bind();glBindVertexArray(me.cortex.voxy.client.core.gl.GlVertexArray.STATIC_VAO);
        if(this.curvature.enabled())glUniform4f(20,this.curvature.protectedRadiusBlocks(),this.curvature.inverseTwoRadius(),1,0);
        glBindTextureUnit(0,Minecraft.getInstance().getTextureManager().getTexture(BeaconRenderer.BEAM_LOCATION).getId());glBindSampler(0,sampler);
        glBindTextureUnit(1,source);glBindTextureUnit(2,terrain);glBindTextureUnit(3,snapshot);for(int i=1;i<4;i++)glBindSampler(i,0);
        glUniformMatrix4fv(4,false,transform.set(view.vanillaProjection).invert().get(matrix));glUniformMatrix4fv(8,false,transform.set(view.projection).invert().get(matrix));
        glUniform2f(12,view.width,view.height);
        boolean zeroToOne=glGetInteger(GL_CLIP_DEPTH_MODE)==GL_ZERO_TO_ONE;glUniform2f(15,zeroToOne?1:2,zeroToOne?0:-1);
        if(this.patched)glUniform1f(16,view.frameId&255);
        float tick=Math.floorMod(Minecraft.getInstance().level.getGameTime(),40)+partial;glUniform2f(13,(float)Math.toRadians(tick*2.25-45),-tick*.2f);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER,8,descriptions.id);
        projectionView.set(view.projection).mul(view.modelView);
        for(int index=0;index<count;index++) {
            var owner=selected[index];
            if(this.curvature.enabled())glUniform3f(17,(float)(owner.pos.getX()+.5-view.cameraX),(float)(owner.pos.getY()-view.cameraY),(float)(owner.pos.getZ()+.5-view.cameraZ));
            glUniformMatrix4fv(0,false,transform.set(projectionView).translate((float)(owner.pos.getX()+.5-view.cameraX),(float)(owner.pos.getY()-view.cameraY),(float)(owner.pos.getZ()+.5-view.cameraZ)).get(matrix));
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
    void bridgeSource(Viewport<?> view,int framebuffer) {
        if(!rendered)return;
        glBindFramebuffer(GL_FRAMEBUFFER,framebuffer);glDisable(GL_STENCIL_TEST);glEnable(GL_DEPTH_TEST);glDepthFunc(GL_LEQUAL);glColorMask(false,false,false,false);
        sourceBridge.bind();glBindTextureUnit(0,depth.getDepthTex().id);glBindSampler(0,0);
        glUniformMatrix4fv(1,false,transform.set(view.projection).invert().get(matrix));
        glUniformMatrix4fv(5,false,view.vanillaProjection.get(matrix));glUniform2f(9,view.width,view.height);
        boolean zeroToOne=glGetInteger(GL_CLIP_DEPTH_MODE)==GL_ZERO_TO_ONE;glUniform2f(10,zeroToOne?1:2,zeroToOne?0:-1);
        sourceBridge.blit();glColorMask(true,true,true,true);
    }
    void free(){shader.free();merge.delete();if(sourceBridge!=null)sourceBridge.delete();depth.free();descriptions.free();MemoryUtil.memFree(staging);glDeleteSamplers(sampler);}
}
