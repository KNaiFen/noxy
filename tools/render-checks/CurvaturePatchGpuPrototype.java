import java.util.List;
import java.util.ArrayList;
import java.lang.Math;
import org.joml.*;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import static org.lwjgl.opengl.GL46C.*;

/** Actual finite patch triangles against unit geometry; tool shaders, not production rendering. */
public final class CurvaturePatchGpuPrototype {
    static final int W=256,H=128;
    record Image(float[] world,float[] depth,double rasterBound) {}
    static int shader(int type,String source) {
        int shader=glCreateShader(type);glShaderSource(shader,source);glCompileShader(shader);
        if(glGetShaderi(shader,GL_COMPILE_STATUS)==0)throw new AssertionError(glGetShaderInfoLog(shader));return shader;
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
        int error=glGetError();if(error!=GL_NO_ERROR)throw new AssertionError("GL error "+error);GLFW.glfwDestroyWindow(window);GLFW.glfwTerminate();
        System.out.println("PATCH_RASTER_PASS cases="+cases+" covered="+covered+" interior="+interior+" interiorGaps=0 silhouetteMaskChanges="+maskChanges);
        System.out.println("ERROR inversePositionMaxBlocks="+maxReconstruction+" sameRayReferenceDistanceMax="+maxReferenceDifference+" verticalBound="+(256.0/4096)+" numericalAllowance=.002");
        System.out.println("RASTER subpixelBoundMax="+maxRasterBound+" disabledBaselineMax="+maxOffError+" horizontalMax="+maxHorizontal+" verticalMax="+maxVertical);
        System.out.println("REFERENCE orthographicRayBoundMax="+maxRayBound+" nonTangentIncidence=true");
        System.out.println("NOT_PRODUCTION tool shaders/orthographic views; pixel quality threshold, actual shadow/Photon/perspective and lifecycle unverified");
    }
}
