import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.*;
import org.objectweb.asm.tree.*;

/** Named Minecraft/Forge test dependency to production SRG; external mod jars are the real release jars. */
public class RemapDependency {
    public static void main(String[] args)throws Exception {
        Map<String,String> methods=new HashMap<>(),fields=new HashMap<>();
        for(String line:Files.readAllLines(Path.of(args[0]))){var p=line.split(" ");
            if(p[0].equals("MD:"))methods.put(p[1]+p[2],p[3].substring(p[3].lastIndexOf('/')+1));
            if(p[0].equals("FD:"))fields.put(p[1],p[2].substring(p[2].lastIndexOf('/')+1));
        }
        try(var input=new ZipFile(args[1]);var output=new ZipOutputStream(Files.newOutputStream(Path.of(args[2])))){
            Map<String,ClassNode> types=new HashMap<>();
            for(var entry:Collections.list(input.entries()))if(entry.getName().endsWith(".class")){
                var node=new ClassNode();new ClassReader(input.getInputStream(entry)).accept(node,ClassReader.SKIP_CODE|ClassReader.SKIP_DEBUG|ClassReader.SKIP_FRAMES);types.put(node.name,node);
            }
            Remapper remapper=new Remapper(){
                String member(Map<String,String> mapping,String owner,String key,String original){
                    String mapped=mapping.get(owner+'/'+key);if(mapped!=null)return mapped;
                    ClassNode node=types.get(owner);if(node==null)return original;
                    if(node.superName!=null){mapped=member(mapping,node.superName,key,original);if(!mapped.equals(original))return mapped;}
                    for(String parent:node.interfaces){mapped=member(mapping,parent,key,original);if(!mapped.equals(original))return mapped;}return original;
                }
                public String mapMethodName(String owner,String name,String desc){return member(methods,owner,name+desc,name);}
                public String mapFieldName(String owner,String name,String desc){return member(fields,owner,name,name);}
            };
            for(var entry:Collections.list(input.entries())){
                byte[] bytes=input.getInputStream(entry).readAllBytes();
                if(entry.getName().endsWith(".class")){var writer=new ClassWriter(0);new ClassReader(bytes).accept(new ClassRemapper(writer,remapper),0);bytes=writer.toByteArray();}
                output.putNextEntry(new ZipEntry(entry.getName()));output.write(bytes);output.closeEntry();
            }
        }
    }
}
