import jdk.jfr.consumer.*;
import java.nio.file.*;
import java.util.*;

/** Streaming JFR summary; avoids exporting recordings as multi-gigabyte JSON. */
public class JfrOptimizationSummary {
    public static void main(String[] args)throws Exception {
        Map<String,Long> methods=new HashMap<>(),groups=new HashMap<>(),threads=new HashMap<>(),mainMethods=new HashMap<>(),mainStacks=new HashMap<>();long samples=0;
        try(var recording=new RecordingFile(Path.of(args[0]))){
            while(recording.hasMoreEvents()){
                var event=recording.readEvent();
                if(!event.getEventType().getName().equals("jdk.ExecutionSample"))continue;
                var stack=event.getStackTrace();if(stack==null)continue;
                samples++;
                var names=new ArrayList<String>();
                for(var frame:stack.getFrames())names.add(frame.getMethod().getType().getName()+"."+frame.getMethod().getName());
                if(!names.isEmpty())methods.merge(names.getFirst(),1L,Long::sum);
                String thread=event.getThread("sampledThread").getJavaName();
                threads.merge(thread,1L,Long::sum);
                if(thread.equals("Render thread")&&!names.isEmpty()){
                    mainMethods.merge(names.getFirst(),1L,Long::sum);
                    mainStacks.merge(String.join(" <- ",names.subList(0,Math.min(14,names.size()))),1L,Long::sum);
                }
                String group="other";
                for(var candidate:new String[][]{{"mesh","RenderDataFactory"},{"save","SectionSavingService"},{"coverage","CoverageStore"},{"load","ActiveSectionTracker"},{"scheduler","MultiThreadPrioritySemaphore"},{"chunk_compile","ChunkBuilderMeshingTask"}})
                    if(names.stream().anyMatch(n->n.contains(candidate[1]))){group=candidate[0];break;}
                groups.merge(group,1L,Long::sum);
            }
        }
        System.out.println("execution_samples="+samples);
        groups.entrySet().stream().sorted(Map.Entry.<String,Long>comparingByValue().reversed()).forEach(System.out::println);
        methods.entrySet().stream().sorted(Map.Entry.<String,Long>comparingByValue().reversed()).limit(30).forEach(System.out::println);
        System.out.println("threads:");
        threads.entrySet().stream().sorted(Map.Entry.<String,Long>comparingByValue().reversed()).forEach(System.out::println);
        System.out.println("render_thread_methods:");
        mainMethods.entrySet().stream().sorted(Map.Entry.<String,Long>comparingByValue().reversed()).limit(30).forEach(System.out::println);
        System.out.println("render_thread_stacks:");
        mainStacks.entrySet().stream().sorted(Map.Entry.<String,Long>comparingByValue().reversed()).limit(10).forEach(System.out::println);
    }
}
