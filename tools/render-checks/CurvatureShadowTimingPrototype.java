import java.util.ArrayList;
import java.util.List;

/** Explicit scheduling reference: no claim that a production render hook can run this order yet. */
public final class CurvatureShadowTimingPrototype {
    record Snapshot(long generation,double camera,double radius) {}
    record Map(Snapshot snapshot,int cascade,double lightDepth) {}
    static final class Shadow {
        final Map[] pending=new Map[3];
        List<Map> published=List.of();
        Snapshot target;
        void begin(Snapshot snapshot) { target=snapshot;java.util.Arrays.fill(pending,null); }
        void draw(int cascade) {
            if(target==null)throw new IllegalStateException("No frozen snapshot");
            double distance=512-target.camera;
            pending[cascade]=new Map(target,cascade,40-distance*distance/(2*target.radius));
        }
        boolean publish() {
            for(Map map:pending)if(map==null)return false;
            for(Map map:pending)if(!map.snapshot.equals(target))throw new AssertionError("Mixed generation");
            published=List.of(pending.clone());return true;
        }
        void cancel() {target=null;java.util.Arrays.fill(pending,null);}
    }
    public static void main(String[] args) {
        var current=new Snapshot(1,0,4096);
        var next=new Snapshot(2,8,4096);
        var shadow=new Shadow();
        shadow.begin(current);
        shadow.draw(0);
        if(shadow.publish())throw new AssertionError("Partial cascade publication");
        shadow.draw(1);shadow.draw(2);
        if(!shadow.publish())throw new AssertionError("Complete round not published");
        double oldDepth=shadow.published.get(0).lightDepth;
        // Existing order: publish previous work, update uniforms/sample, then finish draws this frame.
        var consumed=new ArrayList<Long>();
        for(int frame=0;frame<4;frame++) {
            if(frame>0)shadow.publish();
            consumed.add(shadow.published.get(0).snapshot.generation);
            var snapshot=new Snapshot(frame+2,(frame+1)*8,4096);
            shadow.begin(snapshot);shadow.draw(0);shadow.draw(1);shadow.draw(2);
        }
        if(!consumed.equals(List.of(1L,2L,3L,4L)))throw new AssertionError("Expected one-frame lag");
        double newDepth=40-Math.pow(512-next.camera,2)/(2*next.radius);
        if(Math.abs(oldDepth-newDepth)<.1)throw new AssertionError("Movement did not change shadow shape");
        // An accurate same-frame reference must explicitly complete and publish before its receiver pass.
        shadow.begin(next);shadow.draw(0);shadow.draw(1);shadow.draw(2);shadow.publish();
        if(shadow.published.get(0).snapshot!=next)throw new AssertionError("Reference used wrong snapshot");
        shadow.begin(current);shadow.draw(0);shadow.cancel();
        if(shadow.publish())throw new AssertionError("Cancelled round published");
        shadow.begin(next);shadow.draw(1);shadow.draw(2);
        if(shadow.publish())throw new AssertionError("Cancelled far map leaked into new round");
        shadow.draw(0);shadow.publish();
        System.out.println("CURVATURE_SHADOW_TIMING_PASS cascades=3 laggedGenerations="+consumed
                +" movedCasterDepthDelta="+Math.abs(oldDepth-newDepth));
        System.out.println("NOT_VALIDATED production hook availability, real light matrices, texel drift, GPU cost, receiver history");
    }
}
