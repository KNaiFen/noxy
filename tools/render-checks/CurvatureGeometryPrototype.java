import java.util.ArrayList;
import java.util.List;

/** Bounded geometry experiment; not the end-to-end production shader/shadow prototype. */
public final class CurvatureGeometryPrototype {
    record Point(double x,double y,double z) {}
    record Snapshot(double x,double z,double protectedRadius,double radius) {
        double drop(double px,double pz) {
            double d=Math.max(Math.hypot(px-x,pz-z)-protectedRadius,0);
            return d*d/(2*radius);
        }
        Point bend(Point p) { return new Point(p.x,p.y-drop(p.x,p.z),p.z); }
        Point unbend(Point p) { return new Point(p.x,p.y+drop(p.x,p.z),p.z); }
    }
    record Bounds(double minX,double minY,double minZ,double maxX,double maxY,double maxZ) {
        Bounds bend(Snapshot s) {
            double nearX=Math.max(minX,Math.min(s.x,maxX)),nearZ=Math.max(minZ,Math.min(s.z,maxZ));
            double nearest=Math.hypot(nearX-s.x,nearZ-s.z);
            double farthest=Math.hypot(Math.max(Math.abs(minX-s.x),Math.abs(maxX-s.x)),
                    Math.max(Math.abs(minZ-s.z),Math.abs(maxZ-s.z)));
            double minDrop=Math.pow(Math.max(0,nearest-s.protectedRadius),2)/(2*s.radius);
            double maxDrop=Math.pow(Math.max(0,farthest-s.protectedRadius),2)/(2*s.radius);
            return new Bounds(minX,minY-maxDrop,minZ,maxX,maxY-minDrop,maxZ);
        }
        boolean contains(Point p) { return p.x>=minX&&p.x<=maxX&&p.y>=minY-1e-9&&p.y<=maxY+1e-9&&p.z>=minZ&&p.z<=maxZ; }
    }
    // Prototype support: all touching faces share one stable world grid and the same spacing.
    // No adaptive per-face spacing: that would reintroduce unmatched edge vertices.
    static List<Point> edge(double start,double end,double fixed,double height,int step) {
        var result=new ArrayList<Point>();
        result.add(new Point(start,height,fixed));
        for(double x=(Math.floor(start/step)+1)*step;x<end;x+=step)result.add(new Point(x,height,fixed));
        result.add(new Point(end,height,fixed));return result;
    }
    static Point axisPoint(int axis,double along,double fixed,double other) {
        return switch(axis) {
            case 0 -> new Point(along,fixed,other);
            case 1 -> new Point(fixed,along,other);
            default -> new Point(fixed,other,along);
        };
    }
    static List<Point> unitEdge(int axis,int start,int end,int fixed,int other,Snapshot snapshot) {
        var result=new ArrayList<Point>();
        for(int i=start;i<=end;i++)result.add(snapshot.bend(axisPoint(axis,i,fixed,other)));
        return result;
    }
    static Point mix(Point a,Point b,double t) {
        return new Point(a.x*(1-t)+b.x*t,a.y*(1-t)+b.y*t,a.z*(1-t)+b.z*t);
    }
    static double triangleError(Snapshot snapshot,Point a,Point b,Point c,double u,double v) {
        Point p=new Point(a.x*(1-u-v)+b.x*u+c.x*v,a.y*(1-u-v)+b.y*u+c.y*v,a.z*(1-u-v)+b.z*u+c.z*v);
        Point aa=snapshot.bend(a),bb=snapshot.bend(b),cc=snapshot.bend(c);
        double interpolated=aa.y*(1-u-v)+bb.y*u+cc.y*v;
        return Math.abs(snapshot.bend(p).y-interpolated);
    }
    public static void main(String[] args) {
        var snapshot=new Snapshot(0,0,64,4096);
        int checks=0;
        for(int step:new int[]{1,2,4,8,16}) {
            var coarse=edge(-64,64,128,40,step);
            var left=edge(-64,0,128,40,step);var right=edge(0,64,128,40,step);
            var combined=new ArrayList<>(left);combined.remove(combined.size()-1);combined.addAll(right);
            if(!coarse.equals(combined))throw new AssertionError("Shared edge mismatch");
            for(int i=0;i<coarse.size();i++) {
                if(!snapshot.bend(coarse.get(i)).equals(snapshot.bend(combined.get(i))))throw new AssertionError("Bent T seam");
                checks++;
            }
        }
        var bounds=new Bounds(-128,-8,-64,256,96,192);
        var bent=bounds.bend(snapshot);
        double maxInverseError=0,maxChordError=0;
        for(int x=-128;x<=256;x+=4)for(int z=-64;z<=192;z+=4)for(int y:new int[]{-8,96}) {
            var p=new Point(x,y,z);var q=snapshot.bend(p);
            if(!bent.contains(q))throw new AssertionError("Non-conservative box");
            maxInverseError=Math.max(maxInverseError,Math.abs(snapshot.unbend(q).y-y));checks++;
        }
        // Analytic inverse of a rasterized chord differs from the original flat surface.
        for(int step:new int[]{1,2,4,8,16,32})for(int x=-256;x<256;x+=step) {
            var a=snapshot.bend(new Point(x,40,128));var b=snapshot.bend(new Point(x+step,40,128));
            var middle=new Point((a.x+b.x)/2,(a.y+b.y)/2,128);
            double error=Math.abs(snapshot.unbend(middle).y-40);
            if(error>step*step/(8.0*snapshot.radius)+1e-9)throw new AssertionError("Chord bound exceeded");
            maxChordError=Math.max(maxChordError,error);checks++;
        }
        var previous=new Snapshot(-8,0,64,4096);
        var world=new Point(256,40,128);var current=snapshot.bend(world);
        var correct=previous.bend(snapshot.unbend(current));
        if(Math.abs(correct.y-current.y)<.01)throw new AssertionError("Stale shadow snapshot negative control missing");
        if(maxInverseError>1e-10)throw new AssertionError("Inverse point mismatch");
        System.out.println("CURVATURE_GEOMETRY_PASS checks="+checks+" inverseMax="+maxInverseError+" chordMaxBlocks="+maxChordError);
        System.out.println("stableGrid=shared spacing; step32 worstBoundBlocks="+(32*32/(8.0*snapshot.radius)));
        // Reference topology: integer endpoints, global unit cells, all three edge directions.
        // This deliberately trades bounded but often prohibitive face count for exact shared vertices.
        int seams=0;
        for(int axis=0;axis<3;axis++)for(int scale:new int[]{1,2,4,8,16})for(int split=-2*scale+1;split<2*scale;split++) {
            var whole=unitEdge(axis,-2*scale,2*scale,128,40,snapshot);
            var parts=unitEdge(axis,-2*scale,split,128,40,snapshot);
            parts.remove(parts.size()-1);parts.addAll(unitEdge(axis,split,2*scale,128,40,snapshot));
            if(!whole.equals(parts))throw new AssertionError("Integer T seam axis="+axis+" scale="+scale+" split="+split);
            seams++;
        }
        Point coarseA=snapshot.bend(new Point(0,40,128)),coarseB=snapshot.bend(new Point(16,40,128));
        Point fineT=snapshot.bend(new Point(3,40,128));
        double unsupportedTGap=Math.abs(fineT.y-mix(coarseA,coarseB,3/16.0).y);
        if(unsupportedTGap<1e-8)throw new AssertionError("Non-grid T counterexample missing");
        double unitTriangleMax=0;
        for(int axis=0;axis<3;axis++)for(int x=-80;x<80;x+=7)for(int z=-80;z<80;z+=7) {
            Point a=axisPoint(axis,x,40,z),b=axisPoint(axis,x+1,40,z),c=axisPoint(axis,x+1,40,z+1);
            for(int u=0;u<=8;u++)for(int v=0;v<=8-u;v++)
                unitTriangleMax=Math.max(unitTriangleMax,triangleError(snapshot,a,b,c,u/8.0,v/8.0));
        }
        // Drop has Hessian operator norm <=1/R, so error <= horizontal triangle diameter^2/(2R).
        double triangleBound=1.0/snapshot.radius;
        if(unitTriangleMax>triangleBound+1e-10)throw new AssertionError("Unit triangle curvature bound");
        long lod16Quads=16L*16,greedy512Quads=512L*512,longObjectQuads=4096L*16;
        System.out.println("UNIT_REFERENCE_PASS seams="+seams+" unitTriangleMax="+unitTriangleMax+" conservativeBound="+triangleBound);
        System.out.println("COUNTEREXAMPLE step16 integerT3GapBlocks="+unsupportedTGap);
        System.out.println("CAPACITY quads_per_16x16="+lod16Quads+" quads_per_512x512="+greedy512Quads+" quads_per_4096x16="+longObjectQuads);
        System.out.println("NOT_PRODUCTION unit grid can cost 256x per unmerged L4 face; noninteger/rotated object seams, shaders/shadows, pixel/GPU cost, publish order unverified");
    }
}
