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
        System.out.println("NOT_VALIDATED arbitrary T endpoints, production quads/shadow, pixel error, GPU cost, motion, publish order");
    }
}
