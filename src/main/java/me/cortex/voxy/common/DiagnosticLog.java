package me.cortex.voxy.common;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.RollingFileAppender;
import org.apache.logging.log4j.core.appender.AsyncAppender;
import org.apache.logging.log4j.core.appender.rolling.DefaultRolloverStrategy;
import org.apache.logging.log4j.core.appender.rolling.SizeBasedTriggeringPolicy;
import org.apache.logging.log4j.core.appender.rolling.OnStartupTriggeringPolicy;
import org.apache.logging.log4j.core.appender.rolling.CompositeTriggeringPolicy;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.AppenderRef;
import org.apache.logging.log4j.core.layout.AbstractStringLayout;
import org.apache.logging.log4j.message.ObjectMessage;
import org.apache.logging.log4j.message.ParameterizedMessage;
import org.apache.logging.log4j.status.StatusLogger;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

/** Shared, bounded diagnostic output for Noxy and its remote LOD integration. */
public final class DiagnosticLog {
    private static final Gson JSON=new GsonBuilder().disableHtmlEscaping().create();
    private static final Gson SUMMARY_JSON=new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();
    private static final String SESSION=UUID.randomUUID().toString();
    private static final long START=System.nanoTime();
    private static final long START_EPOCH=System.currentTimeMillis();
    private static final Path DIRECTORY=Path.of("logs","voxy-diagnostics");
    private static final LoggerContext CONTEXT=(LoggerContext)LogManager.getContext(false);
    private static final org.apache.logging.log4j.Logger EVENTS=LogManager.getLogger("VoxyDiagnostics");
    private static final Pattern FIELD=Pattern.compile("(?:^| )([a-zA-Z_][a-zA-Z_0-9]*)=");
    private static final Pattern VARIABLE_NUMBER=Pattern.compile("(?<![a-zA-Z])[-+]?\\d+(?:\\.\\d+)?");
    private static final Map<String,Template> templates=new java.util.concurrent.ConcurrentHashMap<>();
    private record Field(String name,String segment,int value,int count){}
    private record Template(String type,List<Field> fields){}
    private static final Map<String,Map<String,Object>> latest=new LinkedHashMap<>();
    private static final Map<String,Map<String,Object>> issues=new LinkedHashMap<>();
    private static final Map<String,Long> levels=new LinkedHashMap<>();
    private static final Map<String,Map<String,Object>> intervals=new LinkedHashMap<>();
    private static final Map<String,Map<String,Long>> counters=new LinkedHashMap<>();
    private static long records,summaryAt,overflow;
    private static int queuePeak;
    private static boolean installed;
    private static volatile org.apache.logging.log4j.core.config.Configuration installedConfig;
    private static AsyncAppender asynchronous;

    public static void initialize(){
        var context=CONTEXT;
        var config=context.getConfiguration();
        if(installedConfig==config)return;
        synchronized(context){
        if(installedConfig==config)return;
        // Both mods compile this implementation; one appender owns their shared output.
        if(config.getAppender("VoxyDiagnosticAsync")!=null){installedConfig=config;return;}
        var appender=RollingFileAppender.newBuilder().withName("VoxyDiagnosticFile")
                .withFileName(DIRECTORY.resolve("latest.jsonl").toString())
                .withFilePattern(DIRECTORY.resolve("archive-%i.jsonl.gz").toString())
                .withAppend(true).withImmediateFlush(true).withBufferedIo(true).withBufferSize(8192)
                .withPolicy(CompositeTriggeringPolicy.createPolicy(OnStartupTriggeringPolicy.createPolicy(1),SizeBasedTriggeringPolicy.createPolicy("8 MB")))
                .withStrategy(DefaultRolloverStrategy.createStrategy("4","1","max",null,null,true,config))
                .withLayout(new Layout()).setConfiguration(config).build();
        appender.start();config.addAppender(appender);
        asynchronous=AsyncAppender.newBuilder().setName("VoxyDiagnosticAsync").setConfiguration(config)
                .setAppenderRefs(new AppenderRef[]{AppenderRef.createAppenderRef(appender.getName(),Level.INFO,null)})
                .setBufferSize(2048).setBlocking(true).setIncludeLocation(false).setShutdownTimeout(10000).build();
        asynchronous.start();config.addAppender(asynchronous);
        for(String name:List.of("VoxyDiagnostics","Voxy","me.cortex.voxy","dev.voxydistant")){
            var logger=config.getLoggers().get(name);
            if(logger==null){logger=new LoggerConfig(name,Level.INFO,!name.equals("VoxyDiagnostics"));config.addLogger(name,logger);}
            logger.addAppender(asynchronous,Level.INFO,null);
        }
        installedConfig=config;
        context.updateLoggers();
        if(!installed){
            installed=true;
            context.addPropertyChangeListener(change->{if(change.getPropertyName().equals("config"))initialize();});
            Runtime.getRuntime().addShutdownHook(new Thread(()->{asynchronous.stop();summary();},"Voxy diagnostic summary"));
            event("diagnostics","SESSION start java={} vm={} os={} arch={} processors={} max_heap_bytes={} schema={} archive_mib={} archive_files={}",
                    System.getProperty("java.version"),System.getProperty("java.vm.name"),System.getProperty("os.name"),System.getProperty("os.arch"),
                    Runtime.getRuntime().availableProcessors(),Runtime.getRuntime().maxMemory(),1,8,4);
        }
        }
    }

    /** Keep native field types from the existing key=value templates. */
    public static void event(String component,String template,Object... values){
        initialize();
        var parsed=templates.computeIfAbsent(template,DiagnosticLog::parse);
        var message=new LinkedHashMap<String,Object>();message.put("component",component);message.put("event",parsed.type);
        message.put("fields",fields(parsed,values));
        EVENTS.info(new ObjectMessage(message));
    }
    private static Map<String,Object> fields(Template template,Object[] values){
        var fields=new LinkedHashMap<String,Object>();
        for(var field:template.fields){
            if(field.segment.equals("{}"))fields.put(field.name,jsonValue(values[field.value]));
            else fields.put(field.name,new ParameterizedMessage(field.segment,Arrays.copyOfRange(values,field.value,field.value+field.count)).getFormattedMessage());
        }
        return fields;
    }
    private static Template parse(String template){
        var fields=new ArrayList<Field>();
        var matcher=FIELD.matcher(template);var matches=new ArrayList<java.util.regex.MatchResult>();
        while(matcher.find())matches.add(matcher.toMatchResult());
        int value=0,position=0;
        for(int i=0;i<matches.size();i++){
            var field=matches.get(i);int end=i+1<matches.size()?matches.get(i+1).start():template.length();
            while(position<field.end()){int slot=template.indexOf("{}",position);if(slot<0||slot>=field.end())break;value++;position=slot+2;}
            String segment=template.substring(field.end(),end).strip();int count=0;
            for(int slot=segment.indexOf("{}");slot>=0;slot=segment.indexOf("{}",slot+2))count++;
            fields.add(new Field(field.group(1),segment,value,count));
            value+=count;position=end;
        }
        String[] words=template.split(" ",3);
        String type=words[0]+(words.length>1&&!words[1].contains("=")?" "+words[1]:"");
        return new Template(type,List.copyOf(fields));
    }
    private static Object jsonValue(Object value){
        if(value==null||value instanceof Number||value instanceof Boolean||value instanceof String)return value;
        if(value instanceof Map<?,?> map){var result=new LinkedHashMap<String,Object>();map.forEach((k,v)->result.put(String.valueOf(k),jsonValue(v)));return result;}
        if(value instanceof Collection<?> collection)return collection.stream().map(DiagnosticLog::jsonValue).toList();
        if(value.getClass().isArray()){var result=new ArrayList<>();for(int i=0;i<java.lang.reflect.Array.getLength(value);i++)result.add(jsonValue(java.lang.reflect.Array.get(value,i)));return result;}
        return value.toString();
    }

    private static synchronized void remember(Map<String,Object> row){
        records++;
        queuePeak=Math.max(queuePeak,2048-asynchronous.getQueueRemainingCapacity());
        levels.merge(row.get("level").toString(),1L,Long::sum);
        row=new LinkedHashMap<>(row);row.remove("stacktrace");
        String key=row.get("component")+":"+row.get("event");
        if(row.get("fields") instanceof Map<?,?> fields){
            for(String context:List.of("player","world","dimension","op"))if(fields.containsKey(context))key+=":"+fields.get(context);
            var saved=latest.get(key);
            if(fields.get("metrics") instanceof Map<?,?> metrics){
                var merged=new LinkedHashMap<String,Object>();
                if(saved!=null&&saved.get("fields") instanceof Map<?,?> previous&&previous.get("metrics") instanceof Map<?,?> old)old.forEach((k,v)->merged.put(k.toString(),v));
                metrics.forEach((k,v)->merged.put(k.toString(),v));
                var copy=new LinkedHashMap<String,Object>();fields.forEach((k,v)->copy.put(k.toString(),v));copy.put("metrics",merged);row.put("fields",copy);
            }
            for(String name:List.of("blocked_attempts","retry_reasons","reasons","reason_ticks","request_state_ticks"))if(fields.get(name) instanceof Map<?,?> counts&&!counts.isEmpty()){
                String counterKey=key+":"+name;
                if(counters.containsKey(counterKey)||counters.size()<128){var totals=counters.computeIfAbsent(counterKey,k->new LinkedHashMap<>());counts.forEach((k,v)->totals.merge(k.toString(),((Number)v).longValue(),Long::sum));}
                else overflow++;
            }
        }
        if(latest.containsKey(key)||latest.size()<256)latest.put(key,row);else overflow++;
        if(row.get("fields") instanceof Map<?,?> fields&&fields.get("interval_ms") instanceof Number duration&&duration.doubleValue()>0&&fields.get("payload_mbps") instanceof Number speed){
            var aggregate=intervals.get(key);
            if(aggregate==null&&intervals.size()<64){aggregate=new LinkedHashMap<>();aggregate.put("samples",0L);aggregate.put("seconds",0d);aggregate.put("active_interval_seconds",0d);aggregate.put("payload_bytes",0L);aggregate.put("active_min_mbps",0d);aggregate.put("max_mbps",0d);intervals.put(key,aggregate);}
            if(aggregate!=null){
                long bytes=((Number)fields.get("payload_bytes")).longValue();
                aggregate.put("samples",(long)aggregate.get("samples")+1);
                aggregate.put("seconds",(double)aggregate.get("seconds")+duration.doubleValue()/1000);
                aggregate.put("payload_bytes",(long)aggregate.get("payload_bytes")+bytes);
                if(bytes>0){
                    aggregate.put("active_interval_seconds",(double)aggregate.get("active_interval_seconds")+duration.doubleValue()/1000);
                    double minimum=(double)aggregate.get("active_min_mbps");aggregate.put("active_min_mbps",minimum==0?speed.doubleValue():Math.min(minimum,speed.doubleValue()));aggregate.put("max_mbps",Math.max((double)aggregate.get("max_mbps"),speed.doubleValue()));
                    aggregate.put("active_interval_mean_mbps",(long)aggregate.get("payload_bytes")*8/(double)aggregate.get("active_interval_seconds")/1e6);
                }
                aggregate.put("including_idle_mean_mbps",(long)aggregate.get("payload_bytes")*8/(double)aggregate.get("seconds")/1e6);
            }else overflow++;
        }
        if(!row.get("level").equals("INFO")){
            String signature=row.get("logger")+":"+VARIABLE_NUMBER.matcher(row.get("message").toString()).replaceAll("#");
            // Exception locations distinguish failures without retaining every repeated stack.
            if(row.containsKey("exception_type"))signature=row.get("logger")+":"+row.get("exception_type")+":"+row.get("exception_site");
            var previous=issues.get(signature);
            if(previous!=null){previous.put("count",((long)previous.get("count"))+1);previous.put("last_epoch_ms",row.get("epoch_ms"));previous.put("last",row);}
            else if(issues.size()<64){var issue=new LinkedHashMap<String,Object>();issue.put("count",1L);issue.put("first_epoch_ms",row.get("epoch_ms"));issue.put("last_epoch_ms",row.get("epoch_ms"));issue.put("first",row);issue.put("last",row);issues.put(signature,issue);}
            else overflow++;
        }
        long now=System.nanoTime();
        if(now-summaryAt>=10_000_000_000L){summaryAt=now;summary();}
    }

    private static synchronized void summary(){
        var report=new LinkedHashMap<String,Object>();
        report.put("schema",1);report.put("session",SESSION);report.put("updated_epoch_ms",System.currentTimeMillis());
        report.put("uptime_ms",(System.nanoTime()-START)/1_000_000);report.put("records",records);
        report.put("summary_overflow",overflow);report.put("levels",levels);report.put("issues",issues.values());report.put("intervals",intervals);report.put("counters",counters);report.put("latest_by_event",latest);
        report.put("heap_used_bytes",ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
        report.put("heap_max_bytes",Runtime.getRuntime().maxMemory());
        report.put("gc_count",ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(g->Math.max(0,g.getCollectionCount())).sum());
        report.put("gc_ms",ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(g->Math.max(0,g.getCollectionTime())).sum());
        report.put("process_cpu_ns",((com.sun.management.OperatingSystemMXBean)ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime());
        report.put("log_queue_capacity",2048);report.put("log_queue_remaining",asynchronous.getQueueRemainingCapacity());report.put("log_queue_peak_observed",queuePeak);
        try{
            var target=DIRECTORY.resolve("summary.json");var temporary=DIRECTORY.resolve("summary.tmp");
            Files.writeString(temporary,SUMMARY_JSON.toJson(report)+"\n",StandardCharsets.UTF_8);
            Files.move(temporary,target,StandardCopyOption.REPLACE_EXISTING);
        }catch(IOException e){StatusLogger.getLogger().error("Cannot write Voxy diagnostic summary",e);}
    }

    private static final class Layout extends AbstractStringLayout {
        private Layout(){super(StandardCharsets.UTF_8);}
        @Override public String toSerializable(LogEvent event){
            var row=new LinkedHashMap<String,Object>();
            row.put("schema",1);row.put("session",SESSION);row.put("epoch_ms",event.getTimeMillis());
            row.put("elapsed_ms",event.getTimeMillis()-START_EPOCH);row.put("level",event.getLevel().name());
            row.put("thread",event.getThreadName());row.put("logger",event.getLoggerName());
            if(event.getMessage() instanceof ObjectMessage object&&object.getParameter() instanceof Map<?,?> data){data.forEach((k,v)->row.put(k.toString(),v));}
            else{
                row.put("component",event.getLoggerName().startsWith("dev.voxydistant")?"voxy-distant":"noxy");
                row.put("event","log "+event.getLevel().name());row.put("message",event.getMessage().getFormattedMessage());
            }
            if(event.getThrown()!=null){
                Throwable thrown=event.getThrown();var trace=new StringWriter();thrown.printStackTrace(new PrintWriter(trace));
                row.put("exception_type",thrown.getClass().getName());
                row.put("exception_site",thrown.getStackTrace().length==0?"":thrown.getStackTrace()[0].toString());
                row.put("stacktrace",trace.toString());
            }
            remember(row);return JSON.toJson(row)+"\n";
        }
    }
    private DiagnosticLog(){}
}
