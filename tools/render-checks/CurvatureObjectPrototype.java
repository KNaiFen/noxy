import java.nio.file.Files;
import java.nio.file.Path;
import org.joml.*;
import java.lang.Math;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import static org.lwjgl.opengl.GL46C.*;

/** Controlled source substitution in the real object.vert. Vertex-stage evidence only. */
public final class CurvatureObjectPrototype {
    static String replace(String source,String old,String replacement) {
        if(source.indexOf(old)<0||source.indexOf(old)!=source.lastIndexOf(old))throw new AssertionError("Production source changed: "+old);
        return source.replace(old,replacement);
    }
    static String source() throws Exception {
        String source=Files.readString(RunRegression.projectPath("src/main/resources/assets/voxy/shaders/objects/object.vert"));
        source=replace(source,"#version 450 core","#version 450 core\n#define OBJECT_MOTION\n");
        String helper="""
            layout(location=240)uniform mat4 currentViewProjection;
            layout(location=244)uniform mat4 previousViewProjection;
            layout(location=248)uniform vec4 currentCurvature;
            layout(location=249)uniform vec4 previousCurvature;
            out vec4 capturedClip;
            vec3 curve(vec3 p,vec4 c){float d=max(length(p.xz-c.xy)-c.z,0.0);return p-vec3(0,d*d/(2.0*c.w),0);}
            vec3 curveNormal(vec3 p,vec3 n,vec4 c){
                vec2 delta=p.xz-c.xy;float r=length(delta);
                vec2 gradient=r>c.z?(1.0-c.z/r)*delta/c.w:vec2(0);
                return vec3(n.x+gradient.x*n.y,n.y,n.z+gradient.y*n.y);
            }
            """;
        source=replace(source,"void main() {",helper+"\nvoid main() {");
        source=replace(source,"gl_Position = (objectPartCount == 0 ? objectMvp : objectPartMvp[part]) * vec4(position, 1.0);",
                "vec3 world=((objectPartCount == 0 ? objectMvp : objectPartMvp[part])*vec4(position,1)).xyz;\n gl_Position=currentViewProjection*vec4(curve(world,currentCurvature),1);");
        source=replace(source,"worldNormal = (objectPartCount == 0 ? objectNormal : objectPartNormal[part]) * normal;",
                "worldNormal=curveNormal(world,(objectPartCount == 0 ? objectNormal : objectPartNormal[part])*normal,currentCurvature);");
        source=replace(source,"previousObjectClip = (objectPartCount == 0 ? previousObjectMvp : previousPartMvp[part]) * vec4(position, 1.0);",
                "vec3 oldWorld=((objectPartCount == 0 ? previousObjectMvp : previousPartMvp[part])*vec4(position,1)).xyz;\n previousObjectClip=previousViewProjection*vec4(curve(oldWorld,previousCurvature),1);\n capturedClip=gl_Position;");
        return source;
    }
    static void matrix(int location,Matrix4f matrix) { glUniformMatrix4fv(location,false,matrix.get(new float[16])); }
    static Vector4f clip(Vector3f point,Matrix4f vp,float cx,float cz) {
        double d=Math.max(Math.hypot(point.x-cx,point.z-cz)-64,0);
        return vp.transform(new Vector4f(point.x,(float)(point.y-d*d/8192),point.z,1));
    }
    public static void main(String[] args) throws Exception {
        if(!GLFW.glfwInit())throw new AssertionError("GLFW");
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE,GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR,4);GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR,6);
        long window=GLFW.glfwCreateWindow(16,16,"Curved production object vertex",0,0);
        if(window==0)throw new AssertionError("GL context");
        GLFW.glfwMakeContextCurrent(window);GL.createCapabilities();
        int vertex=glCreateShader(GL_VERTEX_SHADER);glShaderSource(vertex,source());glCompileShader(vertex);
        if(glGetShaderi(vertex,GL_COMPILE_STATUS)==0)throw new AssertionError(glGetShaderInfoLog(vertex));
        int program=glCreateProgram();glAttachShader(program,vertex);
        glTransformFeedbackVaryings(program,new CharSequence[]{"capturedClip","worldNormal","previousObjectClip","objectUv","historyValid"},GL_INTERLEAVED_ATTRIBS);
        glLinkProgram(program);if(glGetProgrami(program,GL_LINK_STATUS)==0)throw new AssertionError(glGetProgramInfoLog(program));
        glDeleteShader(vertex);glUseProgram(program);
        float[] vertices=new float[10*9];
        for(int i=0;i<10;i++){vertices[i*9]=-96+i*32;vertices[i*9+1]=40;vertices[i*9+2]=8;vertices[i*9+4]=1;vertices[i*9+6]=.25f;vertices[i*9+7]=.5f;vertices[i*9+8]=i&1;}
        int vao=glCreateVertexArrays(),vbo=glCreateBuffers(),feedback=glCreateBuffers();
        glNamedBufferData(vbo,vertices,GL_STATIC_DRAW);glVertexArrayVertexBuffer(vao,0,vbo,0,36);
        for(int i=0;i<4;i++){glEnableVertexArrayAttrib(vao,i);glVertexArrayAttribFormat(vao,i,i<2?3:i==2?2:1,GL_FLOAT,false,new int[]{0,12,24,32}[i]);glVertexArrayAttribBinding(vao,i,0);}
        glBindVertexArray(vao);glNamedBufferData(feedback,10L*14*4,GL_STREAM_READ);glBindBufferBase(GL_TRANSFORM_FEEDBACK_BUFFER,0,feedback);
        var current=new Matrix4f[]{new Matrix4f().translation(20,0,0),new Matrix4f().translation(-10,3,4).rotateZ(.2f)};
        var previous=new Matrix4f[]{new Matrix4f().translation(16,0,0),new Matrix4f().translation(-14,3,4).rotateZ(.1f)};
        var vp=new Matrix4f().scaling(.002f,.01f,.002f);var oldVp=new Matrix4f().scaling(.0021f,.009f,.002f);
        matrix(240,vp);matrix(244,oldVp);glUniform4f(248,0,0,64,4096);glUniform4f(249,-8,4,64,4096);
        int checks=0;double maxError=0;
        for(boolean parts:new boolean[]{false,true})for(int history:new int[]{0,1}) {
            matrix(0,current[0]);matrix(24,previous[0]);
            glUniformMatrix3fv(4,false,new Matrix3f(current[0]).get(new float[9]));
            glUniform1i(29,parts?2:0);glUniform1i(28,history);
            for(int i=0;i<2;i++) {matrix(32+i,current[i]);matrix(144+i,previous[i]);
                glUniformMatrix3fv(96+i,false,new Matrix3f(current[i]).get(new float[9]));glUniform2f(208+i,i*.125f,0);}
            glEnable(GL_RASTERIZER_DISCARD);glBeginTransformFeedback(GL_POINTS);glDrawArrays(GL_POINTS,0,10);glEndTransformFeedback();glDisable(GL_RASTERIZER_DISCARD);
            float[] actual=new float[140];glGetNamedBufferSubData(feedback,0,actual);
            for(int i=0;i<10;i++) {
                int part=parts?i&1:0;var local=new Vector3f(vertices[i*9],40,8);
                var world=current[part].transformPosition(new Vector3f(local));var oldWorld=previous[part].transformPosition(new Vector3f(local));
                var now=clip(world,vp,0,0);var old=clip(oldWorld,oldVp,-8,4);
                var normal=current[part].transformDirection(new Vector3f(0,1,0));
                double r=Math.hypot(world.x,world.z),factor=r>64?(1-64/r)/4096:0;
                var bentNormal=new Vector3f((float)(normal.x+factor*world.x*normal.y),normal.y,(float)(normal.z+factor*world.z*normal.y));
                float[] expected={now.x,now.y,now.z,now.w,bentNormal.x,bentNormal.y,bentNormal.z,old.x,old.y,old.z,old.w,.25f+(parts?part*.125f:0),.5f};
                for(int j=0;j<13;j++){double error=Math.abs(actual[i*14+j]-expected[j]);maxError=Math.max(maxError,error);if(error>2e-6)throw new AssertionError("Object curve mismatch parts="+parts+" vertex="+i+" component="+j+" actual="+actual[i*14+j]+" expected="+expected[j]);checks++;}
                if(Float.floatToRawIntBits(actual[i*14+13])!=history)throw new AssertionError("History validity");
                // Motion is previous unjittered UV minus current UV; compare captured current/previous clip.
                double motionX=(actual[i*14+7]/actual[i*14+10]-actual[i*14]/actual[i*14+3])*.5;
                if(Math.abs(motionX-(old.x/old.w-now.x/now.w)*.5)>2e-6)throw new AssertionError("Previous/current curved motion");
            }
        }
        glBindBufferBase(GL_TRANSFORM_FEEDBACK_BUFFER,0,0);glBindVertexArray(0);glUseProgram(0);
        glDeleteBuffers(vbo);glDeleteBuffers(feedback);glDeleteVertexArrays(vao);glDeleteProgram(program);
        int error=glGetError();if(error!=GL_NO_ERROR)throw new AssertionError("GL error "+error);
        GLFW.glfwDestroyWindow(window);GLFW.glfwTerminate();
        System.out.println("OBJECT_CURVATURE_VERTEX_PASS checks="+checks+" maxError="+maxError+" ordinary/parts history=0/1");
        System.out.println("real object.vert controlled model-to-world substitution; per-vertex F/J^-T and previous snapshot clip/UV verified");
        System.out.println("NOT_VALIDATED rasterized long-face tessellation, production uniforms, Photon receiver, shadow targets, actual motion fragment/history lifecycle");
    }
}
