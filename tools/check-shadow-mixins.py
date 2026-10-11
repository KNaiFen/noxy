"""Apply native Iris/Embeddium hooks with Forge's Mixin 0.8.5, named and SRG; no game launch."""
from pathlib import Path
import os, json, subprocess, zipfile

ROOT=Path(__file__).resolve().parents[1]
BUILD=ROOT/'versions/1.20.1-forge/build'
OUT=ROOT/'build/shadow-mixins'; OUT.mkdir(parents=True,exist_ok=True)
JAVA=Path(os.environ.get('JAVA_HOME','C:/Program Files/Java/jdk-21'))/'bin'
cache=Path.home()/'.gradle/caches/modules-2/files-2.1'
paths=(BUILD/'render-check-classpath.txt').read_text().split(os.pathsep)
mixin=next((cache/'org.spongepowered/mixin/0.8.5').rglob('mixin-0.8.5.jar'))
paths=[str(mixin) if Path(p).name.startswith('mixin-0.8.') else p for p in paths]
extras=next((cache/'io.github.llamalad7/mixinextras-forge/0.5.4').rglob('mixinextras-forge-0.5.4.jar'))
with zipfile.ZipFile(extras) as z:(OUT/'mixinextras.jar').write_bytes(z.read('META-INF/jars/MixinExtras-0.5.4.jar'))
paths.insert(0,str(OUT/'mixinextras.jar'))
cp=os.pathsep.join([str(OUT),*paths])
mixins=['iris.MixinProgramSet','iris.MixinIrisRenderingPipeline','iris.MixinIris','iris.MixinStandardMacros',
        'sodium.AccessorSodiumWorldRenderer','sodium.AccessorRenderSectionManager','sodium.MixinRenderSectionManager','iris.MixinIrisSamplers']
targets=['net.irisshaders.iris.shaderpack.programs.ProgramSet','net.irisshaders.iris.pipeline.IrisRenderingPipeline',
         'net.irisshaders.iris.Iris','net.irisshaders.iris.gl.shader.StandardMacros',
         'me.jellysquid.mods.sodium.client.render.SodiumWorldRenderer','me.jellysquid.mods.sodium.client.render.chunk.RenderSectionManager',
         'net.irisshaders.iris.samplers.IrisSamplers']
(OUT/'offline.mixins.json').write_text(json.dumps({'required':True,'minVersion':'0.8.5','package':'me.cortex.voxy.client.mixin',
    'compatibilityLevel':'JAVA_17','refmap':'voxy.refmap.json','client':mixins,'injectors':{'defaultRequire':1}}))
(OUT/'targets.txt').write_text('\n'.join(targets))
def run(argv,name):
    with (OUT/(name+'.log')).open('w',encoding='utf-8') as log:
        r=subprocess.run([str(x) for x in argv],cwd=OUT,stdout=log,stderr=subprocess.STDOUT)
    if r.returncode:
        print((OUT/(name+'.log')).read_text(encoding='utf-8',errors='replace'))
        raise SystemExit(r.returncode)
    print('PASS '+name,flush=True)
run([JAVA/'javac.exe','-proc:none','-cp',cp,'-d',OUT,ROOT/'tools/render-checks/ShadowMixinCheck.java',ROOT/'tools/render-checks/RemapDependency.java'],'compile')
run([JAVA/'java.exe','-cp',cp,'ShadowMixinCheck','named',OUT/'targets.txt',OUT/'named'],'named-forge085')
reverse=[]
for line in (BUILD/'moddev/artifacts/intermediateToNamed.srg').read_text().splitlines():
    p=line.split()
    if p[0]=='MD:':reverse.append('MD: '+' '.join([p[3],p[4],p[1],p[2]]))
    elif p[0]=='FD:':reverse.append('FD: '+' '.join([p[2],p[1]]))
(OUT/'named-to-srg.srg').write_text('\n'.join(reverse)+'\n')
forge=BUILD/'moddev/artifacts/forge-1.20.1-47.4.20.jar'
run([JAVA/'java.exe','-cp',cp,'RemapDependency',OUT/'named-to-srg.srg',forge,OUT/'forge-srg.jar'],'remap-forge')
version=next(line.split('=',1)[1].strip() for line in (ROOT/'gradle.properties').read_text().splitlines() if line.startswith('mod_version'))
release=BUILD/f'libs/voxy-{version}+1.20.1-legacyforge.jar'
srg=[str(OUT),str(release),str(OUT/'forge-srg.jar')]
for raw in paths:
    p=Path(raw)
    if p in [BUILD/'classes/java/main',BUILD/'resources/main',forge]:continue
    for mod,ver in [('oculus','1.20.1-1.8.0'),('embeddium','0.3.31+mc1.20.1')]:
        if p.name.startswith(mod+'-'):
            raw=str(next((cache/'maven.modrinth'/mod/ver).rglob(f'{mod}-{ver}.jar')))
    srg.append(raw)
run([JAVA/'java.exe','-cp',os.pathsep.join(srg),'ShadowMixinCheck','srg',OUT/'targets.txt',OUT/'srg'],'srg-forge085')
