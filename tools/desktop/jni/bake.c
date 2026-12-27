// Offline AO + soft sun shadow baker. stdin-free: bake <in> <out>.  gcc -O3 -march=native -ffast-math -fopenmp
// in:  int nt, nq, aoRays, sunRays; float maxDist, lx,ly,lz, sunRadius; float tri[nt][9]; float q[nq][6]
// out: float ao[nq], sun[nq]
#include <stdio.h>
#include <stdlib.h>
#include <math.h>
#include <string.h>
typedef struct { float lo[3], hi[3]; int a, n; } Node; // n>0 leaf(first=a,count=n) else children a,a+1
static float (*T)[9]; static int* id; static Node* N; static int nn;
static void bounds(int s,int e,float*lo,float*hi){ for(int k=0;k<3;k++){lo[k]=1e30;hi[k]=-1e30;} for(int i=s;i<e;i++) for(int v=0;v<9;v++){float x=T[id[i]][v];int k=v%3; if(x<lo[k])lo[k]=x; if(x>hi[k])hi[k]=x;} }
static int ax; static int cmp(const void*a,const void*b){ float*p=T[*(int*)a],*q=T[*(int*)b]; float d=p[ax]+p[ax+3]+p[ax+6]-q[ax]-q[ax+3]-q[ax+6]; return d<0?-1:d>0; }
static void build(int n,int s,int e){ Node*o=&N[n]; bounds(s,e,o->lo,o->hi); if(e-s<=4){o->a=s;o->n=e-s;return;}
  float d[3]; for(int k=0;k<3;k++)d[k]=o->hi[k]-o->lo[k]; ax=d[0]>d[1]?(d[0]>d[2]?0:2):(d[1]>d[2]?1:2); qsort(id+s,e-s,4,cmp);
  int m=(s+e)/2,c=nn; nn+=2; o->a=c;o->n=0; build(c,s,m); build(c+1,m,e); }
static float trace(const float*o,const float*d,float tmax,int any){ float iv[3]={1/(fabsf(d[0])<1e-9?1e-9f:d[0]),1/(fabsf(d[1])<1e-9?1e-9f:d[1]),1/(fabsf(d[2])<1e-9?1e-9f:d[2])}; int st[64],sp=0; st[sp++]=0; float best=tmax;
  while(sp){ Node*n=&N[st[--sp]]; float t0=0,t1=best; for(int k=0;k<3;k++){float a=(n->lo[k]-o[k])*iv[k],b=(n->hi[k]-o[k])*iv[k]; float mn=a<b?a:b,mx=a<b?b:a; if(mn>t0)t0=mn; if(mx<t1)t1=mx;} if(t0>t1)continue;
    if(!n->n){st[sp++]=n->a;st[sp++]=n->a+1;continue;}
    for(int i=0;i<n->n;i++){ float*t=T[id[n->a+i]]; float e1[3],e2[3],p[3],s[3],q[3]; for(int k=0;k<3;k++){e1[k]=t[3+k]-t[k];e2[k]=t[6+k]-t[k];s[k]=o[k]-t[k];}
      p[0]=d[1]*e2[2]-d[2]*e2[1];p[1]=d[2]*e2[0]-d[0]*e2[2];p[2]=d[0]*e2[1]-d[1]*e2[0]; float det=e1[0]*p[0]+e1[1]*p[1]+e1[2]*p[2]; if(fabsf(det)<1e-12f)continue; float f=1/det;
      float u=f*(s[0]*p[0]+s[1]*p[1]+s[2]*p[2]); if(u<0||u>1)continue; q[0]=s[1]*e1[2]-s[2]*e1[1];q[1]=s[2]*e1[0]-s[0]*e1[2];q[2]=s[0]*e1[1]-s[1]*e1[0];
      float v=f*(d[0]*q[0]+d[1]*q[1]+d[2]*q[2]); if(v<0||u+v>1)continue; float h=f*(e2[0]*q[0]+e2[1]*q[1]+e2[2]*q[2]); if(h>0&&h<best){best=h; if(any)return h;} } }
  return best; }
static unsigned rnd(unsigned*s){ *s^=*s<<13;*s^=*s>>17;*s^=*s<<5;return *s; }
static float r01(unsigned*s){ return (rnd(s)&0xffffff)/16777216.f; }
static void basis(const float*n,float*t,float*b){ float a[3]={0,0,0}; a[fabsf(n[0])<.7f?0:1]=1; t[0]=n[1]*a[2]-n[2]*a[1];t[1]=n[2]*a[0]-n[0]*a[2];t[2]=n[0]*a[1]-n[1]*a[0]; float l=1/sqrtf(t[0]*t[0]+t[1]*t[1]+t[2]*t[2]); for(int k=0;k<3;k++)t[k]*=l; b[0]=n[1]*t[2]-n[2]*t[1];b[1]=n[2]*t[0]-n[0]*t[2];b[2]=n[0]*t[1]-n[1]*t[0]; }
int main(int c,char**v){ FILE*f=fopen(v[1],"rb"); int h[4]; float p[5]; fread(h,4,4,f); fread(p,4,5,f); int nt=h[0],nq=h[1],A=h[2],S=h[3]; float md=p[0],*L=p+1,rad=p[4];
  T=malloc(nt*36L+36); float(*Q)[6]=malloc(nq*24L); fread(T,36,nt,f); fread(Q,24,nq,f); fclose(f);
  id=malloc(nt*4L+4); for(int i=0;i<nt;i++)id[i]=i; N=malloc(sizeof(Node)*(nt*2L+4)); nn=1; build(0,0,nt);
  float*ao=malloc(nq*4L),*sun=malloc(nq*4L); float lt[3],lb[3]; float ln=1/sqrtf(L[0]*L[0]+L[1]*L[1]+L[2]*L[2]); for(int k=0;k<3;k++)L[k]*=ln; basis(L,lt,lb);
  #pragma omp parallel for schedule(dynamic,512)
  for(int i=0;i<nq;i++){ unsigned s=i*2654435761u+12345; float*n=Q[i]+3,t[3],b[3],o[3]; basis(n,t,b); float eps=md*0.0015f; for(int k=0;k<3;k++)o[k]=Q[i][k]+n[k]*eps;
    float occ=0; for(int r=0;r<A;r++){ float u=(r+r01(&s))/A, ph=r*2.399963f+r01(&s)*.8f, sr=sqrtf(u), cz=sqrtf(1-u), cx=cosf(ph)*sr, cy=sinf(ph)*sr, d[3]; for(int k=0;k<3;k++)d[k]=t[k]*cx+b[k]*cy+n[k]*cz;
      float hit=trace(o,d,md,0); if(hit<md){float w=1-hit/md; occ+=w*(2-w)*.95f;} } ao[i]=A?1-occ/A:1;
    float lit=0; for(int r=0;r<S;r++){ float q=sqrtf((r+r01(&s))/S)*rad, ph=r*2.399963f+r01(&s); float d[3]; for(int k=0;k<3;k++)d[k]=L[k]+lt[k]*cosf(ph)*q+lb[k]*sinf(ph)*q; if(trace(o,d,1e6,1)>=1e6)lit++; } sun[i]=S?lit/S:1; }
  f=fopen(v[2],"wb"); fwrite(ao,4,nq,f); fwrite(sun,4,nq,f); fclose(f); return 0; }
