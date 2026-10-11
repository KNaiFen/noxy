import jdk.jfr.consumer.*;
import java.nio.file.*;
import java.util.*;

/** Streaming JFR summary; avoids exporting recordings as multi-gigabyte JSON. */
public class JfrOptimizationSummary {
    public static void main(String[] args)throws Exception {
        Map<String,Long> methods=new HashMap<>(),groups=new HashMap<>();long samples=0;
        try(var recording=new RecordingFile(Path.of(args[0]))){
            while(recording.hasMoreEvents()){
                var event=recording.readEvent();
                if(!event.getEventType().getName().equals("jdk.ExecutionSample"))continue;
                var stack=event.getStackTrace();if(stack==null)continue;
                samples++;
                var names=new ArrayList<String>();
                for(var frame:stack.getFrames())names.add(frame.getMethod().getType().getName()+"."+frame.getMethod().getName());
                if(!names.isEmpty())methods.merge(names.getFirst(),1L,Long::sum);
                String group="other";
                for(var candidate:new String[][]{{"mesh","RenderDataFactory"},{"save","SectionSavingService"},{"coverage","CoverageStore"},{"load","ActiveSectionTracker"},{"scheduler","MultiThreadPrioritySemaphore"},{"chunk_compile","ChunkBuilderMeshingTask"}})
                    if(names.stream().anyMatch(n->n.contains(candidate[1]))){group=candidate[0];break;}
                groups.merge(group,1L,Long::sum);
            }
        }
        System.out.println("execution_samples="+samples);
        groups.entrySet().stream().sorted(Map.Entry.<String,Long>comparingByValue().reversed()).forEach(System.out::println);
        methods.entrySet().stream().sorted(Map.Entry.<String,Long>comparingByValue().reversed()).limit(30).forEach(System.out::println);
    }
}
