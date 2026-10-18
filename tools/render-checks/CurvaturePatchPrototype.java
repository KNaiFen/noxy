import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** Finite frozen axis-aligned patch only; boundary union plus clipped grid-cell fans. */
public final class CurvaturePatchPrototype {
    record Line(int axis,int fixedA,int fixedB) {}
    record Edge(Line line,int start,int end) {}
    record Triangle(CurvatureGeometryPrototype.Point a,CurvatureGeometryPrototype.Point b,CurvatureGeometryPrototype.Point c) {}
    record Face(int normal,int fixed,int u0,int u1,int v0,int v1) {
        CurvatureGeometryPrototype.Point point(double u,double v) {
            return switch(normal) {
                case 0 -> new CurvatureGeometryPrototype.Point(fixed,u,v);
                case 1 -> new CurvatureGeometryPrototype.Point(u,fixed,v);
                default -> new CurvatureGeometryPrototype.Point(u,v,fixed);
            };
        }
        List<Edge> edges() {
            return List.of(edge(u0,v0,u1,v0),edge(u1,v0,u1,v1),edge(u0,v1,u1,v1),edge(u0,v0,u0,v1));
        }
        Edge edge(int a,int b,int c,int d) {
            var p=point(a,b);var q=point(c,d);
            if(p.x()!=q.x())return new Edge(new Line(0,(int)p.y(),(int)p.z()),(int)p.x(),(int)q.x());
            if(p.y()!=q.y())return new Edge(new Line(1,(int)p.x(),(int)p.z()),(int)p.y(),(int)q.y());
            return new Edge(new Line(2,(int)p.x(),(int)p.y()),(int)p.z(),(int)q.z());
        }
    }
    static final class Patch {
        final int step;
        final Map<Line,TreeSet<Integer>> endpoints=new HashMap<>();
        Patch(int step,List<Face> faces) {
            this.step=step;
            for(var face:faces)for(var edge:face.edges()) {
                var points=endpoints.computeIfAbsent(edge.line,k->new TreeSet<>());
                points.add(edge.start);points.add(edge.end);
            }
        }
        List<Integer> cuts(Edge edge) {
            var points=new TreeSet<Integer>();points.add(edge.start);points.add(edge.end);
            for(int i=(Math.floorDiv(edge.start,step)+1)*step;i<edge.end;i+=step)points.add(i);
            var registered=endpoints.get(edge.line);
            if(registered!=null)points.addAll(registered.subSet(edge.start,true,edge.end,true));
            return List.copyOf(points);
        }
        List<CurvatureGeometryPrototype.Point> points(Edge edge,CurvatureGeometryPrototype.Snapshot snapshot) {
            var points=new ArrayList<CurvatureGeometryPrototype.Point>();
            for(int i:cuts(edge)) {
                var line=edge.line;
                points.add(snapshot.bend(CurvatureGeometryPrototype.axisPoint(line.axis,i,line.fixedA,line.fixedB)));
            }
            return points;
        }
        List<Triangle> mesh(Face face) {
            var triangles=new ArrayList<Triangle>();
            // Grid clipping is per finite face, never propagated through other faces.
            for(int u=face.u0;u<face.u1;) {
                int nextU=Math.min(face.u1,(Math.floorDiv(u,step)+1)*step);
                for(int v=face.v0;v<face.v1;) {
                    int nextV=Math.min(face.v1,(Math.floorDiv(v,step)+1)*step);
                    var cell=new Face(face.normal,face.fixed,u,nextU,v,nextV);
                    // Each perimeter interval forms one triangle with the cell's center.
                    var center=cell.point((u+nextU)/2.0,(v+nextV)/2.0);
                    for(var edge:cell.edges()) {
                        var cuts=cuts(edge);var line=edge.line;
                        for(int i=1;i<cuts.size();i++) {
                            var a=CurvatureGeometryPrototype.axisPoint(line.axis,cuts.get(i-1),line.fixedA,line.fixedB);
                            var b=CurvatureGeometryPrototype.axisPoint(line.axis,cuts.get(i),line.fixedA,line.fixedB);
                            var crossX=(a.y()-center.y())*(b.z()-center.z())-(a.z()-center.z())*(b.y()-center.y());
                            var crossY=(a.z()-center.z())*(b.x()-center.x())-(a.x()-center.x())*(b.z()-center.z());
                            var crossZ=(a.x()-center.x())*(b.y()-center.y())-(a.y()-center.y())*(b.x()-center.x());
                            double oriented=face.normal==0?crossX:face.normal==1?crossY:crossZ;
                            triangles.add(oriented>0?new Triangle(center,a,b):new Triangle(center,b,a));
                        }
                    }
                    v=nextV;
                }
                u=nextU;
            }
            return triangles;
        }
    }
    public static void main(String[] args) {
        var snapshot=new CurvatureGeometryPrototype.Snapshot(0,0,64,4096);
        int cases=0;long maxTriangles=0;
        for(int normal=0;normal<3;normal++)for(int scale:new int[]{1,2,4,8,16})for(int step:new int[]{2,4,8,16})
            for(int t=-2*scale+1;t<2*scale;t++) {
                int lo=-2*scale,hi=2*scale;
                var coarse=new Face(normal,128,-scale,0,lo,hi);
                var fineA=new Face(normal,128,0,scale,lo,t);
                var fineB=new Face(normal,128,0,scale,t,hi);
                var patch=new Patch(step,List.of(coarse,fineA,fineB));
                var reordered=new Patch(step,List.of(fineB,fineA,coarse));
                var whole=patch.points(coarse.edge(0,lo,0,hi),snapshot);
                if(!whole.equals(reordered.points(coarse.edge(0,lo,0,hi),snapshot)))throw new AssertionError("Registration order changed union");
                var split=patch.points(fineA.edge(0,lo,0,t),snapshot);
                split.remove(split.size()-1);split.addAll(patch.points(fineB.edge(0,t,0,hi),snapshot));
                if(!whole.equals(split))throw new AssertionError("Frozen patch shared segment mismatch");
                long triangles=0;
                for(var f:List.of(coarse,fineA,fineB)) {
                    var mesh=patch.mesh(f);triangles+=mesh.size();
                    double area=0;
                    for(var triangle:mesh) {
                        var a=triangle.a;var b=triangle.b;var c=triangle.c;
                        double crossX=(b.y()-a.y())*(c.z()-a.z())-(b.z()-a.z())*(c.y()-a.y());
                        double crossY=(b.z()-a.z())*(c.x()-a.x())-(b.x()-a.x())*(c.z()-a.z());
                        double crossZ=(b.x()-a.x())*(c.y()-a.y())-(b.y()-a.y())*(c.x()-a.x());
                        double signed=f.normal==0?crossX:f.normal==1?crossY:crossZ;
                        if(signed<=0)throw new AssertionError("Fan winding/degeneracy");
                        area+=signed/2;
                    }
                    if(area!=(long)(f.u1-f.u0)*(f.v1-f.v0))throw new AssertionError("Fan coverage area");
                }
                // M<=8N endpoint occurrences; one can affect <=4 cells and <=2 intervals per face.
                long cells=0;
                for(var f:List.of(coarse,fineA,fineB)) {
                    long nu=Math.floorDiv(f.u1-1,step)-Math.floorDiv(f.u0,step)+1;
                    long nv=Math.floorDiv(f.v1-1,step)-Math.floorDiv(f.v0,step)+1;
                    cells+=nu*nv;
                }
                if(triangles>4*cells+64L*3*3)throw new AssertionError("Patch capacity bound");
                maxTriangles=Math.max(maxTriangles,triangles);cases++;
            }
        // Long integer-aligned object face: bounded cells, not unit tessellation.
        var longFace=new Face(1,40,-2048,2048,-8,8);
        var patch=new Patch(16,List.of(longFace));
        long longTriangles=patch.mesh(longFace).size();
        if(longTriangles!=2048)throw new AssertionError("Long face clipping count");
        double maxFanError=0;
        for(int axis=0;axis<3;axis++)for(int start=-80;start<80;start+=13) {
            var face=new Face(axis,40,start,start+16,-8,8);
            var center=face.point(start+8,0);
            for(var edge:face.edges()) {
                var p=CurvatureGeometryPrototype.axisPoint(edge.line.axis,edge.start,edge.line.fixedA,edge.line.fixedB);
                var q=CurvatureGeometryPrototype.axisPoint(edge.line.axis,edge.end,edge.line.fixedA,edge.line.fixedB);
                for(int u=0;u<=8;u++)for(int v=0;v<=8-u;v++)
                    maxFanError=Math.max(maxFanError,CurvatureGeometryPrototype.triangleError(snapshot,center,p,q,u/8.0,v/8.0));
            }
        }
        if(maxFanError>16.0*16/snapshot.radius()+1e-10)throw new AssertionError("Fan diameter curvature bound");
        System.out.println("PATCH_PASS cases="+cases+" maxTriangles="+maxTriangles+" long4096x16Triangles="+longTriangles);
        System.out.println("ERROR fanMaxBlocks="+maxFanError+" step16ConservativeBound="+(256.0/snapshot.radius()));
        System.out.println("LIMIT frozen complete finite patch; late neighbour requires new shared version; rotated/noninteger object seams and production lifecycle unverified");
    }
}
