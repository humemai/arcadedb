import io.github.jbellis.jvector.vector.*;
import io.github.jbellis.jvector.vector.types.*;
import java.util.*;
public class Check {
  static double dot(float[] a,int x,float[] b,int y,int n){double s=0;for(int i=0;i<n;i++)s+=(double)a[x+i]*b[y+i];return s;}
  static double l2(float[] a,int x,float[] b,int y,int n){double s=0;for(int i=0;i<n;i++){double d=(double)a[x+i]-b[y+i];s+=d*d;}return s;}
  public static void main(String[] z) throws Exception {
    System.setProperty("jvector.vectorization_provider","default");
    VectorizationProvider p=VectorizationProvider.getInstance(); VectorUtilSupport u=p.getVectorUtilSupport(); VectorTypeSupport t=p.getVectorTypeSupport();
    Random r=new Random(1); float[] a=new float[400],b=new float[400]; for(int i=0;i<400;i++){a[i]=r.nextFloat()-.5f;b[i]=r.nextFloat()-.5f;}
    VectorFloat<?> va=t.createFloatVector(a),vb=t.createFloatVector(b); int bad=0,checks=0;
    for(int n=1;n<=260;n++)for(int o=0;o<9;o++){ checks++;
      double d=dot(a,o,b,2*o,n),l=l2(a,o,b,2*o,n),c=d/Math.sqrt(dot(a,o,a,o,n)*dot(b,2*o,b,2*o,n));
      float D=u.dotProduct(va,o,vb,2*o,n),L=u.squareDistance(va,o,vb,2*o,n),C=u.cosine(va,o,vb,2*o,n);
      if(Math.abs(D-d)>2e-5||Math.abs(L-l)>2e-5||Math.abs(C-c)>2e-5){bad++;System.out.println("WRONG "+n+" "+o+" "+D+" "+d);} }
    float[] nan=a.clone();nan[77]=Float.NaN; System.out.println("nan "+u.dotProduct(t.createFloatVector(nan),vb)+" "+u.squareDistance(t.createFloatVector(nan),vb));
    try{u.dotProduct(va,390,vb,0,20);System.out.println("NO BOUND");}catch(IndexOutOfBoundsException e){System.out.println("bound ok");}
    System.out.println(checks+" checks, "+bad+" wrong");
    // with the garbage collector busy moving arrays
    int threads=Integer.parseInt(z[0]); Thread[] ts=new Thread[threads]; long[] ns=new long[threads*16]; int[] wrong=new int[1];
    for(int dim:new int[]{128,768,1536}) for(int way=0;way<3;way++){ final int w=way,dm=dim; for(int k=0;k<threads;k++){final int id=k;ts[k]=new Thread(()->{Random q=new Random(id);VectorFloat<?>[] v=new VectorFloat<?>[64];for(int i=0;i<64;i++){float[] f=new float[dm];for(int j=0;j<dm;j++)f[j]=q.nextFloat()-.5f;v[i]=t.createFloatVector(f);}
       float s=0;int N=400000;long from=System.nanoTime();for(int i=0;i<N;i++){VectorFloat<?> x=v[i&63],y=v[i*7&63];s+=w==0?u.dotProduct(x,y):w==1?u.squareDistance(x,y):u.cosine(x,y);}ns[id*16]=(System.nanoTime()-from)/(N/100);if(s==42)System.out.println();});ts[k].start();}
       long sum=0;for(int k=0;k<threads;k++){ts[k].join();sum+=ns[k*16];} System.out.printf("%4d %-6s %7.1f ns%n",dim,w==0?"dot":w==1?"l2":"cosine",sum/(double)threads/100);}
    Thread g=new Thread(()->{for(int i=0;i<200000;i++){byte[][] x=new byte[64][];for(int j=0;j<64;j++)x[j]=new byte[1024];if(x[3].length==1)System.out.println();}});g.start();long n=0;
    while(g.isAlive()){float[] f=new float[768],h=new float[768];for(int j=0;j<768;j++){f[j]=1;h[j]=2;}VectorFloat<?> x=t.createFloatVector(f),y=t.createFloatVector(h);if(u.dotProduct(x,y)!=1536f||u.squareDistance(x,y)!=768f||Math.abs(u.cosine(x,y)-1)>1e-6)wrong[0]++;n++;}
    System.out.println("while collecting: "+n+" vectors, "+wrong[0]+" wrong; collections "+java.lang.management.ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(q->q.getCollectionCount()).sum());
  }
}
