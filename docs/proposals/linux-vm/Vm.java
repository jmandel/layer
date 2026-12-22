import android.content.*; import android.os.*; import java.io.*; import java.lang.reflect.*;
/** Vm start: runs Linux until told to stop. Console output goes to con; lines added to in are typed. */
public class Vm {
  static final String P="android.system.virtualmachine.", D="/data/local/tmp/linux/";
  static Object call(Object o,String n,Object... a) throws Exception {
    for(Method m:o.getClass().getMethods()) if(m.getName().equals(n)&&m.getParameterCount()==a.length){ try{ return m.invoke(o,a);}catch(IllegalArgumentException e){} catch(InvocationTargetException e){ throw new Exception(n+": "+e.getCause(),e.getCause()); } }
    throw new NoSuchMethodException(n); }
  static long up(){ return SystemClock.elapsedRealtime(); }
  public static void main(String[] a) throws Exception {
    Looper.prepareMainLooper();
    Class<?> at=Class.forName("android.app.ActivityThread");
    Context sys=(Context)at.getMethod("getSystemContext").invoke(at.getMethod("systemMain").invoke(null));
    Context c=new ContextWrapper(sys){ public String getPackageName(){return "com.android.shell";} public String getOpPackageName(){return "com.android.shell";} public Context getApplicationContext(){return this;}
      public File getDataDir(){ return new File(D+"state"); } public File getFilesDir(){ return new File(D+"state/files"); } };
    new File(D+"state/files").mkdirs();
    Object ib=Class.forName(P+"VirtualMachineCustomImageConfig$Builder").getConstructor().newInstance();
    call(ib,"setName","helm-linux"); call(ib,"setKernelPath",D+"vmlinuz"); call(ib,"setInitrdPath",D+"initrd");
    for(String s:"root=/dev/vda rw console=hvc0 loglevel=4 net.ifnames=0 systemd.firstboot=off TERM=dumb".split(" ")) call(ib,"addParam",s);
    Class<?> disk=Class.forName(P+"VirtualMachineCustomImageConfig$Disk");
    call(ib,"addDisk",disk.getMethod("RWDisk",String.class).invoke(null,D+"root.ext4"));
    if(a.length>1){ Object d=Class.forName(P+"VirtualMachineCustomImageConfig$DisplayConfig$Builder").getConstructor().newInstance();
      call(d,"setWidth",1280); call(d,"setHeight",800); call(d,"setHorizontalDpi",160); call(d,"setVerticalDpi",160); call(d,"setRefreshRate",30); call(ib,"setDisplayConfig",call(d,"build"));
      Object g=Class.forName(P+"VirtualMachineCustomImageConfig$GpuConfig$Builder").getConstructor().newInstance(); call(g,"setBackend","2d"); call(ib,"setGpuConfig",call(g,"build")); }
    call(ib,"useNetwork",true); call(ib,"useAutoMemoryBalloon",true);
    Object b=Class.forName(P+"VirtualMachineConfig$Builder").getConstructor(Context.class).newInstance(c);
    call(b,"setCustomImageConfig",call(ib,"build")); call(b,"setProtectedVm",false); call(b,"setMemoryBytes",Integer.parseInt(a.length>0?a[0]:"3072")*1048576L);
    call(b,"setCpuTopology",1); call(b,"setDebugLevel",1); call(b,"setVmOutputCaptured",true); call(b,"setVmConsoleInputSupported",true);
    Constructor<?> mc=Class.forName(P+"VirtualMachineManager").getConstructor(Context.class); Object m=mc.newInstance(c);
    try{ call(m,"delete","helm-linux"); }catch(Exception e){}
    long t=up(); Object vm=call(m,"create","helm-linux",call(b,"build")); call(vm,"run");
    System.out.println("started in "+(up()-t)+" ms"); System.out.flush();
    InputStream out=(InputStream)call(vm,"getConsoleOutput"); OutputStream in=(OutputStream)call(vm,"getConsoleInput"); InputStream log=(InputStream)call(vm,"getLogOutput");
    new Thread(()->copy(out,"con")).start(); new Thread(()->copy(log,"log")).start();
    File f=new File(D+"in"); long at0=0; File stop=new File(D+"stop"); stop.delete();
    while(((Integer)call(vm,"getStatus"))==1){
      if(f.length()>at0) try(RandomAccessFile r=new RandomAccessFile(f,"r")){ r.seek(at0); byte[] x=new byte[(int)Math.min(4096,f.length()-at0)]; int n=r.read(x); in.write(x,0,n); in.flush(); at0+=n; }
      for(String cmd:new String[]{"stop","suspend","resume"}){ File k=new File(D+cmd); if(k.exists()){ k.delete(); long s=up(); call(vm,cmd); System.out.println(cmd+" took "+(up()-s)+" ms"); System.out.flush(); } }
      Thread.sleep(50); }
    System.out.println("ended"); System.exit(0);
  }
  static void copy(InputStream i,String n){ try(OutputStream o=new FileOutputStream(D+n)){ byte[] b=new byte[8192]; for(int k;(k=i.read(b))>0;) o.write(b,0,k); }catch(Exception e){ System.out.println(n+": "+e); } }
}
