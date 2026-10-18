import java.util.List;
import java.util.ArrayList;
import java.lang.Math;
import org.joml.*;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import me.cortex.voxy.client.core.gl.shader.ShaderLoader;
import static org.lwjgl.opengl.GL46C.*;

/** Actual finite patch triangles against unit geometry; tool shaders, not production rendering. */
public final class CurvaturePatchGpuPrototype {
    static final int W=256,H=128;
    record Image(float[] world,float[] depth,double rasterBound) {}
    static int shader(int type,String source) {
        int shader=glCreateShader(type);glShaderSource(shader,source);glCompileShader(shader);
        if(glGetShaderi(shader,GL_COMPILE_STATUS)==0)throw new AssertionError(glGetShaderInfoLog(shader));return shader;
    }
    static void encodedShaders() {
        String decoder="""
            layout(binding=8,std430)readonly buffer TriangleSidecar{uint triangleWords[];};
            layout(location=6)uniform int bendEnabled;
            out vec3 capturedPoint;out vec4 capturedPosition;
            vec3 sidecarPoint(){
                uint tri=uint(gl_VertexID)/3u,corner=uint(gl_VertexID)%3u,word=tri*7u;
                Quad raw=quadData[triangleWords[word]];QuadData q;
                setupQuad(q,raw,positionBuffer[gl_BaseInstance],false);
                uint axis=extractFace(raw)>>1;vec3 local=extractPos(raw)*q.lodScale;
                vec2 minimum=axis==0u?local.xz:axis==1u?local.xy:local.yz;
                vec2 uv=vec2(triangleWords[word+1u+corner*2u],triangleWords[word+2u+corner*2u])/128.0;
                // Preserve getFaceSize's actual min-only expansion, applied only at the original quad boundary.
                vec2 expansion=vec2(equal(uv,minimum))*(0.00005*q.lodScale);
                ivec3 base=(getLoDPosition(positionBuffer[gl_BaseInstance])<<getLoDLevel(positionBuffer[gl_BaseInstance]))-baseSectionPos;
                vec3 p=q.basePoint;
                ivec2 localFixed=ivec2(triangleWords[word+1u+corner*2u],triangleWords[word+2u+corner*2u]);
                if(axis==0u)p.xz=vec2(base.xz*4096+localFixed)/128.0-expansion;
                else if(axis==1u)p.xy=vec2(base.xy*4096+localFixed)/128.0-expansion;
                else p.yz=vec2(base.yz*4096+localFixed)/128.0-expansion;
                return p;
            }
            vec4 projectedPoint(vec3 p){if(bendEnabled!=0){float d=max(length(p.xz)-64.0,0.0);p.y-=d*d/8192.0;}return MVP*vec4(p,1);}
            """;
        int[] buffers=new int[6];for(int i=0;i<buffers.length;i++)buffers[i]=glCreateBuffers();
        int vao=glCreateVertexArrays();glBindVertexArray(vao);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER,1,buffers[0]);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,3,buffers[1]);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,4,buffers[2]);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER,5,buffers[3]);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,8,buffers[4]);glBindBufferBase(GL_UNIFORM_BUFFER,0,buffers[5]);
        int[] model=new int[16];java.util.Arrays.fill(model,0,6,0xF0F0);model[7]=-1;
        glNamedBufferData(buffers[1],model,GL_STATIC_DRAW);glNamedBufferData(buffers[2],new int[]{-1},GL_STATIC_DRAW);
        int feedback=glCreateBuffers(),depth=glCreateTextures(GL_TEXTURE_2D),framebuffer=glCreateFramebuffers();
        glTextureStorage2D(depth,1,GL_DEPTH_COMPONENT32F,32,32);glNamedFramebufferTexture(framebuffer,GL_DEPTH_ATTACHMENT,depth,0);glNamedFramebufferDrawBuffer(framebuffer,GL_NONE);glNamedFramebufferReadBuffer(framebuffer,GL_NONE);
        int cases=0;double maxError=0;float maxExpansion=0;
        for(int lod:new int[]{0,4})for(int face=0;face<6;face++)for(boolean bend:new boolean[]{false,true}) {
            int scale=1<<lod,axis=face>>1;int u0=(axis==2?4:3)*scale,v0=(axis==1?4:5)*scale;
            var f=new CurvaturePatchPrototype.Face(axis==0?1:axis==1?2:0,(axis==0?4:axis==1?5:3)*scale+(face&1)*scale,u0,u0+16*scale,v0,v0+16*scale);
            var patch=new CurvaturePatchPrototype.Patch(4*scale,List.of(f));var triangles=patch.mesh(f);int[] words=new int[triangles.size()*7];int offset=0;
            for(var triangle:triangles){var encoded=CurvaturePatchPrototype.encode(triangle,f,0,0,0);System.arraycopy(encoded,0,words,offset,7);offset+=7;}
            glNamedBufferData(buffers[4],words,GL_STATIC_DRAW);glNamedBufferData(buffers[0],new long[]{face|(15L<<3)|(15L<<7)|(3L<<21)|(4L<<16)|(5L<<11)},GL_STATIC_DRAW);
            // Negative world section, with camera integer base chosen to cancel it before float conversion.
            int sx=-3,sy=-2,sz=-5;int a=(lod<<28)|((sy&255)<<20)|((sz>>>4)&0xFFFFF),b=((sx&0xFFFFFF)<<4)|((sz&15)<<28);
            glNamedBufferData(buffers[3],new int[]{a,b},GL_STATIC_DRAW);
            float[] scene=new float[24];float projection=2f/(16*scale);
            if(axis==0){scene[0]=projection;scene[9]=projection;}else if(axis==1){scene[0]=projection;scene[5]=projection;}else{scene[4]=projection;scene[9]=projection;}
            scene[12]=-1-u0*projection;scene[13]=-1-v0*projection;scene[15]=1;
            scene[16]=Float.intBitsToFloat(sx*scale);scene[17]=Float.intBitsToFloat(sy*scale);scene[18]=Float.intBitsToFloat(sz*scale);glNamedBufferData(buffers[5],scene,GL_STREAM_DRAW);
            float[][] captures=new float[2][],images=new float[2][];
            for(int mode=0;mode<2;mode++) {
                String source=ShaderLoader.parse(mode==0?"voxy:lod/gl46/quads3.vert":"voxy:shadow/depth.vert");
                if(mode==1)source=source.replace("#define SECTION_METADATA_BUFFER_BINDING 2","#define POSITION_SCRATCH_BINDING 5");
                source=source.replace("#version 460 core","#version 460 core\n#define PATCHED_SHADER\n");
                String early="vec3 p=sidecarPoint();capturedPoint=p;capturedPosition=projectedPoint(p);gl_Position=capturedPosition;"+(mode==1?"shadow_point=p;inward=vec3(0);":"")+"return;";
                // Shadow's original unreachable setup still needs its source symbols; replace only that lookup.
                if(mode==1)source=source.replace("extractRawPos(sectionData[gl_BaseInstance])","positionBuffer[gl_BaseInstance]");
                source=source.replace("void main() {",decoder+"\nvoid main() {"+early);
                int vertex=shader(GL_VERTEX_SHADER,source),fragment=shader(GL_FRAGMENT_SHADER,mode==0?"#version 460 core\nvoid main(){}":ShaderLoader.parse("voxy:shadow/depth.frag"));
                int program=glCreateProgram();glAttachShader(program,vertex);glAttachShader(program,fragment);glTransformFeedbackVaryings(program,new CharSequence[]{"capturedPoint","capturedPosition"},GL_INTERLEAVED_ATTRIBS);glLinkProgram(program);
                if(glGetProgrami(program,GL_LINK_STATUS)==0)throw new AssertionError(glGetProgramInfoLog(program));glDeleteShader(vertex);glDeleteShader(fragment);glUseProgram(program);glUniform1i(6,bend?1:0);if(mode==1)glUniform1i(0,0);
                int count=triangles.size()*3;glNamedBufferData(feedback,(long)count*7*4,GL_STREAM_READ);glBindBufferBase(GL_TRANSFORM_FEEDBACK_BUFFER,0,feedback);
                glEnable(GL_RASTERIZER_DISCARD);glBeginTransformFeedback(GL_TRIANGLES);glDrawArrays(GL_TRIANGLES,0,count);glEndTransformFeedback();glDisable(GL_RASTERIZER_DISCARD);
                captures[mode]=new float[count*7];glGetNamedBufferSubData(feedback,0,captures[mode]);
                glBindFramebuffer(GL_FRAMEBUFFER,framebuffer);glViewport(0,0,32,32);glClearBufferfv(GL_DEPTH,0,new float[]{1});glEnable(GL_DEPTH_TEST);glDepthFunc(GL_ALWAYS);glDrawArrays(GL_TRIANGLES,0,count);
                images[mode]=new float[1024];glGetTextureImage(depth,0,GL_DEPTH_COMPONENT,GL_FLOAT,images[mode]);glDeleteProgram(program);
                int covered=0;for(float value:images[mode])if(value<1)covered++;if(covered==0)throw new AssertionError("Sidecar decoder raster fixture empty");
            }
            if(!java.util.Arrays.equals(captures[0],captures[1])||!java.util.Arrays.equals(images[0],images[1]))throw new AssertionError("Ordinary/shadow sidecar decoder differs");
            int vertexIndex=0;
            for(var triangle:triangles)for(var point:List.of(triangle.a(),triangle.b(),triangle.c())) {
                double[] expected={point.x(),point.y(),point.z()};int uAxis=axis==2?1:0,vAxis=axis==0?2:axis==1?1:2;
                if(expected[uAxis]==u0)expected[uAxis]-=.00005*scale;if(expected[vAxis]==v0)expected[vAxis]-=.00005*scale;
                for(int c=0;c<3;c++){double error=Math.abs(captures[0][vertexIndex*7+c]-expected[c]);maxError=Math.max(maxError,error);if(error>2e-5)throw new AssertionError("Sidecar full cube EPS decode");}
                maxExpansion=Math.max(maxExpansion,.00005f*scale);vertexIndex++;
            }
            cases++;
        }
        glBindBufferBase(GL_TRANSFORM_FEEDBACK_BUFFER,0,0);for(int buffer:buffers)glDeleteBuffers(buffer);glDeleteBuffers(feedback);glDeleteTextures(depth);glDeleteFramebuffers(framebuffer);glDeleteVertexArrays(vao);
        System.out.println("SIDECAR_DUAL_SHADER_PASS cases="+cases+" stride28 fixed128 actual TF/depth identical maxCpuError="+maxError+" maxMinEdgeExpansion="+maxExpansion+" fullCubeOnly=true");
    }
    static Image draw(int step,List<CurvaturePatchPrototype.Face> faces,int vbo,int framebuffer,int colour,int depth,Matrix4f vp,float cx,float cz,boolean enabled) {
        var patch=new CurvaturePatchPrototype.Patch(step,faces);
        var triangles=new ArrayList<CurvaturePatchPrototype.Triangle>();
        for(var face:faces)triangles.addAll(patch.mesh(face));
        double rasterBound=0;
        var curve=new CurvatureGeometryPrototype.Snapshot(cx,cz,64,4096);
        for(var triangle:triangles) {
            var points=List.of(triangle.a(),triangle.b(),triangle.c());
            var worldPoints=new Vector3d[3];var screen=new Vector2d[3];
            double slope=0;
            for(int j=0;j<3;j++) {
                var p=enabled?curve.bend(points.get(j)):points.get(j);
                worldPoints[j]=new Vector3d(p.x(),p.y(),p.z());
                var clip=vp.transform(new Vector4f((float)p.x(),(float)p.y(),(float)p.z(),1));
                screen[j]=new Vector2d((clip.x/clip.w+1)*W/2,(clip.y/clip.w+1)*H/2);
                slope=Math.max(slope,Math.max(Math.hypot(p.x()-cx,p.z()-cz)-64,0)/4096);
            }
            var a=new Vector2d(screen[1]).sub(screen[0]);var b=new Vector2d(screen[2]).sub(screen[0]);
            double determinant=a.x*b.y-a.y*b.x;
            var u=new Vector3d(worldPoints[1]).sub(worldPoints[0]);var v=new Vector3d(worldPoints[2]).sub(worldPoints[0]);
            var dx=new Vector3d(u).mul(b.y).sub(new Vector3d(v).mul(a.y)).div(determinant);
            var dy=new Vector3d(v).mul(a.x).sub(new Vector3d(u).mul(b.x)).div(determinant);
            // Convex barycentric interpolation of snapped vertices shifts screen position by <=half a subpixel.
            double bound=(dx.length()+dy.length())*Math.scalb(.5,-glGetInteger(GL_SUBPIXEL_BITS))*(1+(enabled?slope:0));
            rasterBound=Math.max(rasterBound,bound);
        }
        float[] vertices=new float[triangles.size()*9];int offset=0;
        for(var triangle:triangles)for(var p:List.of(triangle.a(),triangle.b(),triangle.c())) {
            vertices[offset++]=(float)p.x();vertices[offset++]=(float)p.y();vertices[offset++]=(float)p.z();
        }
        glNamedBufferData(vbo,vertices,GL_STREAM_DRAW);
        glUniformMatrix4fv(0,false,vp.get(new float[16]));glUniform4f(4,cx,cz,64,4096);glUniform1i(5,enabled?1:0);
        glBindFramebuffer(GL_FRAMEBUFFER,framebuffer);glViewport(0,0,W,H);
        glClearBufferfv(GL_COLOR,0,new float[]{0,0,0,0});glClearBufferfv(GL_DEPTH,0,new float[]{1});
        glDrawArrays(GL_TRIANGLES,0,vertices.length/3);
        float[] world=new float[W*H*4],d=new float[W*H];
        glGetTextureImage(colour,0,GL_RGBA,GL_FLOAT,world);glGetTextureImage(depth,0,GL_DEPTH_COMPONENT,GL_FLOAT,d);
        return new Image(world,d,rasterBound);
    }
    static Vector3f unproject(Image image,int i,Matrix4f inverse,float cx,float cz,boolean enabled) {
        var point=inverse.transform(new Vector4f(((i%W)+.5f)/W*2-1,((i/W)+.5f)/H*2-1,image.depth[i]*2-1,1));
        point.div(point.w);
        if(enabled){double d=Math.max(Math.hypot(point.x-cx,point.z-cz)-64,0);point.y+=(float)(d*d/8192);}
        return new Vector3f(point.x,point.y,point.z);
    }
    public static void main(String[] args) {
        if(!GLFW.glfwInit())throw new AssertionError("GLFW");
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE,GLFW.GLFW_FALSE);GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR,4);GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR,6);
        long window=GLFW.glfwCreateWindow(W,H,"Finite curvature patch raster",0,0);if(window==0)throw new AssertionError("GL context");
        GLFW.glfwMakeContextCurrent(window);GL.createCapabilities();
        int vertex=shader(GL_VERTEX_SHADER,"""
            #version 450 core
            layout(location=0)in vec3 position;layout(location=0)uniform mat4 vp;layout(location=4)uniform vec4 curve;
            layout(location=5)uniform int enabled;out vec3 original;
            void main(){original=position;vec3 p=position;float d=max(length(p.xz-curve.xy)-curve.z,0);if(enabled!=0)p.y-=d*d/(2*curve.w);gl_Position=vp*vec4(p,1);}
            """);
        int fragment=shader(GL_FRAGMENT_SHADER,"#version 450 core\nin vec3 original;layout(location=0)out vec4 result;void main(){result=vec4(original,1);}");
        int program=glCreateProgram();glAttachShader(program,vertex);glAttachShader(program,fragment);glLinkProgram(program);
        if(glGetProgrami(program,GL_LINK_STATUS)==0)throw new AssertionError(glGetProgramInfoLog(program));
        glDeleteShader(vertex);glDeleteShader(fragment);glUseProgram(program);
        int vao=glCreateVertexArrays(),vbo=glCreateBuffers();glVertexArrayVertexBuffer(vao,0,vbo,0,12);glEnableVertexArrayAttrib(vao,0);glVertexArrayAttribFormat(vao,0,3,GL_FLOAT,false,0);glVertexArrayAttribBinding(vao,0,0);glBindVertexArray(vao);
        int colour=glCreateTextures(GL_TEXTURE_2D),depth=glCreateTextures(GL_TEXTURE_2D);glTextureStorage2D(colour,1,GL_RGBA32F,W,H);glTextureStorage2D(depth,1,GL_DEPTH_COMPONENT32F,W,H);
        int framebuffer=glCreateFramebuffers();glNamedFramebufferTexture(framebuffer,GL_COLOR_ATTACHMENT0,colour,0);glNamedFramebufferTexture(framebuffer,GL_DEPTH_ATTACHMENT,depth,0);glNamedFramebufferDrawBuffer(framebuffer,GL_COLOR_ATTACHMENT0);
        if(glCheckNamedFramebufferStatus(framebuffer,GL_FRAMEBUFFER)!=GL_FRAMEBUFFER_COMPLETE)throw new AssertionError("FBO");
        glDisable(GL_CULL_FACE);glDisable(GL_BLEND);glEnable(GL_DEPTH_TEST);glDepthFunc(GL_LESS);glDepthMask(true);
        var faces=List.of(new CurvaturePatchPrototype.Face(1,40,-128,0,-32,32),
                new CurvaturePatchPrototype.Face(1,40,0,128,-32,-3),new CurvaturePatchPrototype.Face(1,40,0,128,-3,5),
                new CurvaturePatchPrototype.Face(1,40,0,128,5,32),new CurvaturePatchPrototype.Face(1,40,-256,256,48,64));
        var low=new Matrix4f().ortho(-300,300,-100,100,1,1500).lookAt(new Vector3f(400,110,380),new Vector3f(0,40,0),new Vector3f(0,1,0));
        var light=new Matrix4f().ortho(-300,300,-140,140,1,1500).lookAt(new Vector3f(-300,500,180),new Vector3f(0,40,0),new Vector3f(0,1,0));
        int cases=0,covered=0,interior=0,maskChanges=0;double maxReconstruction=0,maxReferenceDifference=0,maxRasterBound=0,maxOffError=0,maxVertical=0,maxHorizontal=0,maxRayBound=0;
        for(var vp:List.of(low,light))for(float[] origin:new float[][]{{0,0},{-8,4}})for(boolean enabled:new boolean[]{false,true}) {
            var actual=draw(16,faces,vbo,framebuffer,colour,depth,vp,origin[0],origin[1],enabled);
            var reference=draw(1,faces,vbo,framebuffer,colour,depth,vp,origin[0],origin[1],enabled);
            var inverse=new Matrix4f(vp).invert();int caseCovered=0;
            maxRasterBound=Math.max(maxRasterBound,actual.rasterBound);
            var ray=inverse.transformDirection(new Vector3f(0,0,1)).normalize();
            double slope=enabled?(Math.hypot(264,68)-64)/4096:0;
            double incidence=Math.abs(ray.y)-slope*Math.hypot(ray.x,ray.z);
            if(incidence<=0)throw new AssertionError("Unsupported near-tangent view");
            double rayBound=((enabled?257.0/4096:0)+actual.rasterBound+reference.rasterBound+.002)/incidence*(1+slope);
            maxRayBound=Math.max(maxRayBound,rayBound);
            for(int i=0;i<W*H;i++) {
                boolean a=actual.world[i*4+3]>.5f,r=reference.world[i*4+3]>.5f;
                if(a!=r)maskChanges++;
                boolean inside=r&&i%W>0&&i%W<W-1&&i/W>0&&i/W<H-1;
                if(inside)for(int dy=-1;dy<=1;dy++)for(int dx=-1;dx<=1;dx++)inside&=reference.world[(i+dy*W+dx)*4+3]>.5f;
                if(inside){interior++;if(!a)throw new AssertionError("Interior background gap");}
                if(a) {
                    var reconstructed=unproject(actual,i,inverse,origin[0],origin[1],enabled);
                    var original=new Vector3f(actual.world[i*4],actual.world[i*4+1],actual.world[i*4+2]);
                    double error=reconstructed.distance(original);maxReconstruction=Math.max(maxReconstruction,error);
                    maxVertical=Math.max(maxVertical,Math.abs(reconstructed.y-original.y));
                    maxHorizontal=Math.max(maxHorizontal,Math.hypot(reconstructed.x-original.x,reconstructed.z-original.z));
                    if(!enabled)maxOffError=Math.max(maxOffError,error);
                    if(error>(enabled?256.0/4096:0)+actual.rasterBound+.002)throw new AssertionError("F inverse interpolated position bound "+error);
                    caseCovered++;
                }
                if(a&&r) {
                    double delta=unproject(actual,i,inverse,origin[0],origin[1],enabled).distance(unproject(reference,i,inverse,origin[0],origin[1],enabled));
                    maxReferenceDifference=Math.max(maxReferenceDifference,delta);
                    if(delta>rayBound)throw new AssertionError("Same-ray reference incidence bound "+delta);
                    // Also compare the original plane's vertical coordinate without incidence amplification.
                    double height=Math.abs(unproject(actual,i,inverse,origin[0],origin[1],enabled).y-40);
                    if(height>(enabled?257.0/4096:0)+actual.rasterBound+.002)throw new AssertionError("Reference plane-height bound");
                }
            }
            if(caseCovered<100)throw new AssertionError("Insufficient raster samples");covered+=caseCovered;cases++;
        }
        glBindFramebuffer(GL_FRAMEBUFFER,0);glBindVertexArray(0);glUseProgram(0);glDeleteFramebuffers(framebuffer);glDeleteTextures(colour);glDeleteTextures(depth);glDeleteBuffers(vbo);glDeleteVertexArrays(vao);glDeleteProgram(program);
        encodedShaders();
        int error=glGetError();if(error!=GL_NO_ERROR)throw new AssertionError("GL error "+error);GLFW.glfwDestroyWindow(window);GLFW.glfwTerminate();
        System.out.println("PATCH_RASTER_PASS cases="+cases+" covered="+covered+" interior="+interior+" interiorGaps=0 silhouetteMaskChanges="+maskChanges);
        System.out.println("ERROR inversePositionMaxBlocks="+maxReconstruction+" sameRayReferenceDistanceMax="+maxReferenceDifference+" verticalBound="+(256.0/4096)+" numericalAllowance=.002");
        System.out.println("RASTER subpixelBoundMax="+maxRasterBound+" disabledBaselineMax="+maxOffError+" horizontalMax="+maxHorizontal+" verticalMax="+maxVertical);
        System.out.println("REFERENCE orthographicRayBoundMax="+maxRayBound+" nonTangentIncidence=true");
        System.out.println("NOT_PRODUCTION tool shaders/orthographic views; pixel quality threshold, actual shadow/Photon/perspective and lifecycle unverified");
    }
}
