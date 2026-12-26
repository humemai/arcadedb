#include <stdio.h>
#include <stdlib.h>
#define _USE_MATH_DEFINES
#include <windows.h>
#include <math.h>
float arcadedb_vector_dot(const float*,const float*,int);float arcadedb_vector_l2(const float*,const float*,int);void arcadedb_vector_cosine(const float*,const float*,int,float*);
static double now(){LARGE_INTEGER c,f;QueryPerformanceCounter(&c);QueryPerformanceFrequency(&f);return c.QuadPart*1e9/f.QuadPart;}
int main(){static float v[64][1540];for(int i=0;i<64;i++)for(int j=0;j<1540;j++)v[i][j]=rand()/(float)RAND_MAX-.5f;
 for(int n=0;n<300;n++){double d=0,l=0;for(int i=0;i<n;i++){d+=v[1][i+1]*(double)v[2][i+3];double q=v[1][i+1]-(double)v[2][i+3];l+=q*q;}
  if(fabs(d-arcadedb_vector_dot(v[1]+1,v[2]+3,n))>1e-4||fabs(l-arcadedb_vector_l2(v[1]+1,v[2]+3,n))>1e-4)printf("WRONG %d\n",n);}
 int D[]={128,768,1536};for(int k=0;k<3;k++){int n=D[k];volatile float s=0;float o[3];double r[3]={1e30,1e30,1e30};for(int rep=0;rep<9;rep++){double t=now();for(int i=0;i<100000;i++)s+=arcadedb_vector_dot(v[i&63],v[i*7&63],n);double u=now();for(int i=0;i<100000;i++)s+=arcadedb_vector_l2(v[i&63],v[i*7&63],n);double w=now();for(int i=0;i<100000;i++){arcadedb_vector_cosine(v[i&63],v[i*7&63],n,o);s+=o[0]+o[1]+o[2];}double x=now();r[0]=fmin(r[0],u-t);r[1]=fmin(r[1],w-u);r[2]=fmin(r[2],x-w);}
 printf("n %4d dot %6.1f l2 %6.1f cos %6.1f ns %s\n",n,r[0]/1e5,r[1]/1e5,r[2]/1e5,s==0?"":"");}}
