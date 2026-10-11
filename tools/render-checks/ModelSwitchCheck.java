import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import com.google.gson.*;
import com.google.common.collect.ImmutableMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ItemBlockRenderTypes;
import net.minecraft.client.renderer.block.BlockModelShaper;
import net.minecraft.client.renderer.block.model.*;
import net.minecraft.client.renderer.texture.*;
import net.minecraft.client.resources.model.*;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.*;
import net.minecraftforge.client.*;
import org.lwjgl.system.MemoryUtil;
import sun.misc.Unsafe;

/** Replays real model JSON/texture through Forge and the native Noxy CPU rasterizer. */
public class ModelSwitchCheck {
    static Unsafe unsafe;
    static void field(Object object, Class<?> type, String name, Object value) throws Exception {
        Field f=type.getDeclaredField(name);
        unsafe.putObject(object,unsafe.objectFieldOffset(f),value);
    }
    public static void main(String[] args) throws Exception {
        boolean layers=Boolean.parseBoolean(args[1]), enabledDepth=Boolean.parseBoolean(args[2]);
        me.cortex.voxy.common.config.NoxyRenderConfig.CONFIG.forgeModelLayers = layers;me.cortex.voxy.common.config.NoxyRenderConfig.CONFIG.modelDepthComparison = enabledDepth;
        Field singleton=Unsafe.class.getDeclaredField("theUnsafe");singleton.setAccessible(true);unsafe=(Unsafe)singleton.get(null);
        net.minecraft.SharedConstants.tryDetectVersion();
        // Standalone replay initializes registries only; Forge networking needs the game event transformer.
        Field boot=net.minecraft.server.Bootstrap.class.getDeclaredField("isBootstrapped");boot.setAccessible(true);boot.setBoolean(null,true);
        net.minecraft.core.registries.BuiltInRegistries.bootStrap();
        System.out.println("MODEL_REPLAY bootstrap passed");
        Object modLoader=unsafe.allocateInstance(net.minecraftforge.fml.ModLoader.class);
        Field modInstance=net.minecraftforge.fml.ModLoader.class.getDeclaredField("INSTANCE");unsafe.putObject(unsafe.staticFieldBase(modInstance),unsafe.staticFieldOffset(modInstance),modLoader);
        Object mc=unsafe.allocateInstance(Minecraft.class);
        Object manager=unsafe.allocateInstance(ModelManager.class);
        BlockModelShaper shaper=new BlockModelShaper((ModelManager)manager);
        field(manager,ModelManager.class,"blockModelShaper",shaper);
        field(mc,Minecraft.class,"modelManager",manager);
        Field instance=Minecraft.class.getDeclaredField("instance");unsafe.putObject(unsafe.staticFieldBase(instance),unsafe.staticFieldOffset(instance),mc);
        ItemBlockRenderTypes.setFancy(true);
        Map<ResourceLocation,RenderTypeGroup> types=new HashMap<>();
        Method defaults=NamedRenderTypeManager.class.getDeclaredMethod("preRegisterVanillaRenderTypes",Map.class);defaults.setAccessible(true);defaults.invoke(null,types);
        Field named=NamedRenderTypeManager.class.getDeclaredField("RENDER_TYPES");named.setAccessible(true);named.set(null,ImmutableMap.copyOf(types));
        System.out.println("MODEL_REPLAY Forge layers passed");
        var cls=me.cortex.voxy.client.core.model.bakery.SoftwareModelTextureBakery.class;
        var bakery=cls.getConstructor().newInstance();
        Field rf=cls.getDeclaredField("rasterizer");rf.setAccessible(true);
        Object raster=rf.get(bakery);
        Method sampler=raster.getClass().getMethod("setSamplerTexture",int[].class,int.class,int.class);
        Method render=cls.getMethod("renderToOutput",net.minecraft.world.level.block.state.BlockState.class,long.class);
        long buffer=MemoryUtil.nmemAlloc(16*16*8*6);
        try(ZipFile vanilla=new ZipFile(args[0])) {
            for(String id:List.of("offline:forge_glass","offline:solid_holes","minecraft:black_stained_glass","minecraft:glass","minecraft:oak_leaves","minecraft:stone")) {
                String[] key=id.split(":");ZipFile zip=vanilla;
                String sourceName=key[0].equals("offline")?"black_stained_glass":key[1];
                String text=new String(zip.getInputStream(zip.getEntry("assets/minecraft/models/block/"+sourceName+".json")).readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
                if(key[1].equals("forge_glass")) {
                    var json=JsonParser.parseString(text).getAsJsonObject();
                    json.addProperty("render_type","minecraft:translucent");text=json.toString();
                }
                BlockModel model=BlockModel.fromString(text);
                Map<ResourceLocation,BlockModel> models=new HashMap<>();
                models.put(new ResourceLocation("minecraft:block/cube_all"),BlockModel.fromString(new String(vanilla.getInputStream(vanilla.getEntry("assets/minecraft/models/block/cube_all.json")).readAllBytes())));
                models.put(new ResourceLocation("minecraft:block/cube"),BlockModel.fromString(new String(vanilla.getInputStream(vanilla.getEntry("assets/minecraft/models/block/cube.json")).readAllBytes())));
                models.put(new ResourceLocation("minecraft:block/block"),BlockModel.fromString(new String(vanilla.getInputStream(vanilla.getEntry("assets/minecraft/models/block/block.json")).readAllBytes())));
                models.put(new ResourceLocation("minecraft:block/leaves"),BlockModel.fromString(new String(vanilla.getInputStream(vanilla.getEntry("assets/minecraft/models/block/leaves.json")).readAllBytes())));
                model.resolveParents(models::get);
                ResourceLocation texture=model.getMaterial("all").texture();
                byte[] png=zip.getInputStream(zip.getEntry("assets/"+texture.getNamespace()+"/textures/"+texture.getPath()+".png")).readAllBytes();
                java.awt.image.BufferedImage image=javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(png));
                int[] pixels=new int[image.getWidth()*image.getHeight()];
                for(int y=0;y<image.getHeight();y++)for(int x=0;x<image.getWidth();x++) {
                    int argb=image.getRGB(x,y);pixels[y*image.getWidth()+x]=(argb&0xff00ff00)|((argb&255)<<16)|((argb>>>16)&255);
                }
                if(key[1].contains("glass"))Arrays.fill(pixels,0x66191919);
                if(key[1].equals("solid_holes")){Arrays.fill(pixels,0xFF336699);for(int y=0;y<image.getHeight();y++)for(int x=0;x<image.getWidth()/2;x++)pixels[y*image.getWidth()+x]=0;}
                int[] atlas=new int[1024*1024];
                for(int y=0;y<image.getHeight();y++)System.arraycopy(pixels,y*image.getWidth(),atlas,y*1024,image.getWidth());
                sampler.invoke(raster,atlas,1024,1024);
                SpriteContents contents=(SpriteContents)unsafe.allocateInstance(SpriteContents.class);
                for(String dim:List.of("width","height")) {Field f=SpriteContents.class.getDeclaredField(dim);unsafe.putInt(contents,unsafe.objectFieldOffset(f),dim.equals("width")?image.getWidth():image.getHeight());}
                Constructor<TextureAtlasSprite> spriteCtor=TextureAtlasSprite.class.getDeclaredConstructor(ResourceLocation.class,SpriteContents.class,int.class,int.class,int.class,int.class);spriteCtor.setAccessible(true);
                TextureAtlasSprite sprite=spriteCtor.newInstance(new ResourceLocation("minecraft:textures/atlas/blocks.png"),contents,1024,1024,0,0);
                ModelBaker baker=new ModelBaker(){
                    public UnbakedModel getModel(ResourceLocation location){return models.get(location);}
                    public BakedModel bake(ResourceLocation location,ModelState state){throw new AssertionError("Unexpected model dependency "+location);}
                    public BakedModel bake(ResourceLocation location,ModelState state,java.util.function.Function<Material,TextureAtlasSprite> getter){throw new AssertionError("Unexpected model dependency "+location);}
                    public java.util.function.Function<Material,TextureAtlasSprite> getModelTextureGetter(){return material->sprite;}
                };
                BakedModel baked=model.bake(baker,material->sprite,BlockModelRotation.X0_Y0,new ResourceLocation(id));
                // An unknown mod block has the same legacy solid default as this unconfigured vanilla block.
                Block block=switch(key[1]) {case "black_stained_glass"->Blocks.BLACK_STAINED_GLASS;case "glass"->Blocks.GLASS;case "oak_leaves"->Blocks.OAK_LEAVES;case "stone"->Blocks.STONE;default->Blocks.WHITE_CONCRETE;};
                var state=block.defaultBlockState();shaper.replaceCache(Map.of(state,baked));
                int flags=(int)render.invoke(bakery,state,buffer);
                var alphas=new TreeSet<Integer>();for(int i=0;i<16*16*6;i++)alphas.add((MemoryUtil.memGetInt(buffer+i*8)>>>24)&255);
                if(layers && enabledDepth && (key[1].equals("forge_glass") || key[1].equals("black_stained_glass")))
                    if(!alphas.equals(new TreeSet<>(List.of(102))))throw new AssertionError("Glass alpha repeated or lost: "+id+alphas);
                if(key[1].equals("stone") && !alphas.equals(new TreeSet<>(List.of(255))))throw new AssertionError("Stone changed");
                if(key[1].equals("oak_leaves") && (flags&4)!=0)throw new AssertionError("Solid leaf policy changed");
                if(key[1].equals("forge_glass") && ((flags&4)!=0)!=layers)throw new AssertionError("Forge layer switch ignored");
                if(key[1].equals("solid_holes") && (!alphas.equals(new TreeSet<>(List.of(0,255)))||(flags&8)==0))throw new AssertionError("Solid texture holes were filled");
                if(key[1].equals("oak_leaves")){
                    me.cortex.voxy.client.config.VoxyConfig.CONFIG.naturalLeaves=true;
                    var natural=new me.cortex.voxy.client.core.model.bakery.SoftwareModelTextureBakery();
                    try{
                        sampler.invoke(rf.get(natural),atlas,1024,1024);
                        int leafFlags=natural.renderToOutput(state,buffer);
                        if((leafFlags&8)==0||(leafFlags&4)!=0)throw new AssertionError("Natural leaves must use cutout");
                        if(bakery.naturalLeaves)throw new AssertionError("Active bakery changed with mutable config");
                    }finally{natural.free();me.cortex.voxy.client.config.VoxyConfig.CONFIG.naturalLeaves=false;}
                }
                System.out.println(id+" flags="+flags+" alphas="+alphas);
            }
            var entryType=Class.forName("me.cortex.voxy.client.core.model.ModelFactory$ModelEntry");
            var entryCtor=entryType.getDeclaredConstructor(me.cortex.voxy.client.core.model.ColourDepthTextureData[].class,int.class,int.class,boolean.class);entryCtor.setAccessible(true);
            var faces=new me.cortex.voxy.client.core.model.ColourDepthTextureData[6];
            Arrays.fill(faces,new me.cortex.voxy.client.core.model.ColourDepthTextureData(new int[256],new int[256],16,16));
            if(entryCtor.newInstance(faces,-1,-1,false).equals(entryCtor.newInstance(faces,-1,-1,true)))throw new AssertionError("Model deduplication lost cullsSame");
            if(enabledDepth){
            int[] whiteTexture=new int[1024*1024];Arrays.fill(whiteTexture,0xFFFFFFFF);sampler.invoke(raster,whiteTexture,1024,1024);
            var rgbVC=new me.cortex.voxy.client.core.model.bakery.ReuseVertexConsumer();
            for(float[] xy:new float[][]{{0,0},{1,0},{1,1},{0,1}})rgbVC.vertex(xy[0],xy[1],0).uv(.5f,.5f);
            for(int i=0;i<4;i++)MemoryUtil.memPutInt(rgbVC.getAddress()+i*me.cortex.voxy.client.core.model.bakery.ReuseVertexConsumer.VERTEX_FORMAT_SIZE+24,0x996633);
            var rgbRaster=(me.cortex.voxy.client.core.model.bakery.SoftwareRasterizer)raster;
            rgbRaster.setFaceCull(false);rgbRaster.setBlending(false);rgbRaster.clear();
            rgbRaster.raster(new org.joml.Matrix4f().translation(-1,-1,0).scale(2,2,1),rgbVC);
            for(long pixel:rgbRaster.getRawFramebuffer())if((int)pixel!=0xFF996633)throw new AssertionError("RGB or vertex alpha semantics changed: "+Integer.toHexString((int)pixel));
            rgbVC.free();
            int[] quadVertices=new int[32];float[][] quadPositions={{0,0},{1,0},{1,1},{0,1}};
            for(int i=0;i<4;i++){int at=i*8;quadVertices[at]=Float.floatToIntBits(quadPositions[i][0]);quadVertices[at+1]=Float.floatToIntBits(quadPositions[i][1]);quadVertices[at+3]=0x00996633;quadVertices[at+4]=quadVertices[at+5]=Float.floatToIntBits(.5f);}
            var colouredQuad=new BakedQuad(quadVertices,-1,Direction.SOUTH,null,true);
            var capture=new me.cortex.voxy.client.core.model.bakery.ReuseVertexConsumer();capture.quad(colouredQuad,0);
            for(int i=0;i<4;i++)if(MemoryUtil.memGetInt(capture.getAddress()+i*me.cortex.voxy.client.core.model.bakery.ReuseVertexConsumer.VERTEX_FORMAT_SIZE+24)!=0x996633)throw new AssertionError("BakedQuad RGB not captured");capture.free();
            int[] constantTexture=new int[1024*1024];Arrays.fill(constantTexture,0x66191919);sampler.invoke(raster,constantTexture,1024,1024);
            var vc=new me.cortex.voxy.client.core.model.bakery.ReuseVertexConsumer(1);
            var rc=raster.getClass();rc.getMethod("setFaceCull",boolean.class).invoke(raster,false);rc.getMethod("setBlending",boolean.class).invoke(raster,true);rc.getMethod("clear").invoke(raster);
            var matrix=new org.joml.Matrix4f().translation(-1,-1,0).scale(2,2,1);
            Method rasterMethod=rc.getMethod("raster",org.joml.Matrix4f.class,vc.getClass());
            for(float depthFeature:new float[]{.5f,-.5f}) {
                vc.reset();for(float[] xy:new float[][]{{0,0},{1,0},{1,1},{0,1}})vc.vertex(xy[0],xy[1],depthFeature).uv(.5f,.5f);
                rasterMethod.invoke(raster,matrix,vc);
                var fb=(long[])rc.getMethod("getRawFramebuffer").invoke(raster);
                int expected=depthFeature>0?102:162;
                for(long p:fb)if(((int)p>>>24)!=expected)throw new AssertionError("Distinct-depthFeature transparency changed: "+((int)p>>>24)+" != "+expected);
            }
            vc.free();System.out.println("RASTER_DISTINCT_DEPTH_PASS single=102 layered=162 pixels=256 each");
            }
        } finally {MemoryUtil.nmemFree(buffer);cls.getMethod("free").invoke(bakery);}
        System.out.println("MODEL_REPLAY_PASS forgeLayers="+layers+" depth="+enabledDepth);
    }
}
