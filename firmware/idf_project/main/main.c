#include <stdint.h>
#include <math.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <time.h>
#include <sys/time.h>
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "driver/gpio.h"
#include "driver/spi_master.h"
#include "esp_heap_caps.h"
#include "esp_lcd_panel_io.h"
#include "esp_lcd_panel_ops.h"
#include "esp_lcd_panel_vendor.h"
#include "esp_lcd_st7789.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "esp_wifi.h"
#include "esp_event.h"
#include "esp_netif.h"
#include "esp_sntp.h"
#include "nvs.h"
#include "nvs_flash.h"
#include "host/ble_hs.h"
#include "host/ble_gap.h"
#include "host/ble_gatt.h"
#include "nimble/nimble_port.h"
#include "nimble/nimble_port_freertos.h"
#include "services/gap/ble_svc_gap.h"
#include "services/gatt/ble_svc_gatt.h"
#include "os/os_mbuf.h"
#include "fish_sprites.h"

#define W 240
#define H 240
#define FB_W 240
#define FB_H 240
#define PIN_SCLK 4
#define PIN_MOSI 6
#define PIN_TFT_CS 7
#define PIN_TFT_DC 5
#define PIN_TFT_RST 3
#define PIN_TFT_BL 10

enum { SCENE_MENU=0, SCENE_FISH=1, SCENE_POMODORO=2, SCENE_FIREWORKS=3, SCENE_HEART=4 };
enum { TIMER_IDLE=0, TIMER_RUNNING=1, TIMER_PAUSED=2, TIMER_DONE=3 };
enum { CMD_MENU=1, CMD_FISH=2, CMD_FIREWORKS=3, CMD_HEART=4, CMD_TIMER_START=5, CMD_TIMER_PAUSE=6, CMD_TIMER_RESET=7, CMD_CLAIM_FISH=8, CMD_FEED=9, CMD_TAP_GLASS=10, CMD_SET_TIME=11, CMD_WIFI_SSID_CHUNK=12, CMD_WIFI_PASS_CHUNK=13, CMD_WIFI_CONNECT=14, CMD_CLOCK_VISIBLE=15, CMD_GRANT_TOMATO=16, CMD_SYNC_WALLET=17, CMD_COUPLE=18, CMD_FRIEND=19, CMD_SYNC_SPECIES=20 };
static const char *TAG="cyber_fish";
static esp_lcd_panel_handle_t panel;
static uint8_t *fb;
static uint16_t *linebuf;
static uint16_t rgb332_to_565[256];
static esp_lcd_panel_io_handle_t panel_io;
static SemaphoreHandle_t lcd_dma_done;
static int direction=1,frame_no=0;
static float anim_frame=0.0f;
static struct {float x,y;int drift;uint8_t active;} flakes[6];
static float feed_timer=0,scatter_timer=0,tap_timer=0,couple_timer=0,friend_timer=0;
static int feed_x=120,feed_y=50,tap_x=120,tap_y=120;
typedef struct {float x,y,vx,vy,speed,phase;int size,facing;uint16_t color;float heading,turn_timer,speed_timer,speed_scale,speed_goal,entry_target,entry_timer;int8_t entry_dir;uint8_t entering;} fish_agent_t;
// Koi / neon / puffer / tetra / goldfish / angelfish / betta / shark / eel / guppy
static fish_agent_t fish_agents[4]={
    {.x=43,.y=65,.speed=.62f,.size=18,.facing=1,.color=0xfd20,.speed_scale=.7f,.speed_goal=.7f},
    {.x=100,.y=108,.speed=2.25f,.phase=1.4f,.size=10,.facing=-1,.color=0x3dff,.speed_scale=.7f,.speed_goal=.7f},
    {.x=164,.y=145,.speed=.78f,.phase=2.8f,.size=22,.facing=1,.color=0x07ff,.speed_scale=.7f,.speed_goal=.7f},
    {.x=205,.y=68,.speed=2.65f,.phase=4.1f,.size=12,.facing=-1,.color=0xf92d,.speed_scale=.7f,.speed_goal=.7f}
};
// First-boot demo population includes reef fish and a jellyfish.
static uint8_t fish_species[10]={13,14,10,3,1,0,5,4,11,12};
static uint8_t seaweed_count=4;
static uint8_t bio_flags=3;
typedef struct { int x,y,dir; uint8_t age,active; } entry_splash_t;
static entry_splash_t entry_splashes[4];
static const float species_speed[15]={.66f,1.38f,.92f,.70f,.62f,.82f,.58f,1.20f,1.55f,1.05f,.32f,.55f,.88f,.82f,1.28f};
static uint8_t scene_id=SCENE_FISH,timer_state=TIMER_IDLE,own_addr_type;
static uint32_t timer_remaining=0;
static int64_t timer_mark_us=0;
static uint32_t clock_seconds=0;
static int64_t clock_mark_us=0;
static uint8_t clock_valid=0,clock_visible=1;
static char wifi_ssid[33]={0},wifi_pass[65]={0};
static uint8_t wifi_started=0,sntp_started=0;
static uint16_t tomatoes=0,fish_count=1,ble_conn=BLE_HS_CONN_HANDLE_NONE,status_handle;
static void save(void);
static void notify(void);
static const ble_uuid128_t svc_uuid=BLE_UUID128_INIT(0xf0,0xde,0xbc,0x9a,0x78,0x56,0x34,0x12,0x78,0x56,0x34,0x12,0x78,0x56,0x34,0x12);
static const ble_uuid128_t cmd_uuid=BLE_UUID128_INIT(0xf1,0xde,0xbc,0x9a,0x78,0x56,0x34,0x12,0x78,0x56,0x34,0x12,0x78,0x56,0x34,0x12);
static const ble_uuid128_t stat_uuid=BLE_UUID128_INIT(0xf2,0xde,0xbc,0x9a,0x78,0x56,0x34,0x12,0x78,0x56,0x34,0x12,0x78,0x56,0x34,0x12);


static uint16_t col(uint8_t r,uint8_t g,uint8_t b){return(uint16_t)(((r&248)<<8)|((g&252)<<3)|(b>>3));}
static bool lcd_color_trans_done(esp_lcd_panel_io_handle_t io,esp_lcd_panel_io_event_data_t *edata,void *ctx){(void)io;(void)edata;(void)ctx;BaseType_t woken=pdFALSE;xSemaphoreGiveFromISR(lcd_dma_done,&woken);return woken==pdTRUE;}
static void px(int x,int y,uint16_t c){if((unsigned)x<W&&(unsigned)y<H){int rx=W-1-y,ry=x;int sx=rx*FB_W/W,sy=ry*FB_H/H;uint8_t r=(c>>11)&31,g=(c>>5)&63,b=c&31;fb[sy*FB_W+sx]=(uint8_t)(((r>>2)<<5)|((g>>3)<<2)|(b>>3));}}
static void px_blend(int x,int y,uint16_t c,uint8_t alpha){if((unsigned)x<W&&(unsigned)y<H){int rx=W-1-y,ry=x;int sx=rx*FB_W/W,sy=ry*FB_H/H;uint8_t *dst=&fb[sy*FB_W+sx],v=*dst;int dr=((v>>5)&7)*255/7,dg=((v>>2)&7)*255/7,db=(v&3)*255/3;int sr=((c>>11)&31)*255/31,sg=((c>>5)&63)*255/63,sb=(c&31)*255/31;int r=(dr*(255-alpha)+sr*alpha)/255,g=(dg*(255-alpha)+sg*alpha)/255,b=(db*(255-alpha)+sb*alpha)/255;*dst=(uint8_t)(((r*7/255)<<5)|((g*7/255)<<2)|(b*3/255));}}
static void ln(int x,int y,int x2,int y2,uint16_t c){int dx=abs(x2-x),sx=x<x2?1:-1,dy=-abs(y2-y),sy=y<y2?1:-1,er=dx+dy;for(;;){px(x,y,c);if(x==x2&&y==y2)break;int e=2*er;if(e>=dy){er+=dy;x+=sx;}if(e<=dx){er+=dx;y+=sy;}}}
static void circ(int x,int y,int r,uint16_t c,int fill){for(int j=-r;j<=r;j++)for(int i=-r;i<=r;i++){int d=i*i+j*j;if(fill?d<=r*r:(d<=r*r&&d>=(r-1)*(r-1)))px(x+i,y+j,c);}}
static void box(int x,int y,int w,int h,uint16_t c,int fill){for(int j=0;j<h;j++)for(int i=0;i<w;i++)if(fill||i==0||j==0||i==w-1||j==h-1)px(x+i,y+j,c);}
static void draw_fish(int x,int y){uint16_t body=col(0,90,110),edge=col(0,255,220);int m=direction>0?1:-1;for(int j=-14;j<=14;j++)for(int i=-27;i<=27;i++)if(i*i*196+j*j*729<=196*729)px(x+i,y+j,body);for(int a=0;a<360;a+=3)px(x+(int)(27*cosf(a*.0174533f)),y+(int)(14*sinf(a*.0174533f)),edge);ln(x-m*24,y,x-m*43,y+((frame_no&1)?14:-14),edge);ln(x-m*24,y,x-m*43,y-((frame_no&1)?14:-14),edge);circ(x+m*17,y-3,3,0xffff,1);circ(x+m*18,y-3,1,0,1);}
static inline int fish_round(float v){return v>=0.0f?(int)(v+0.5f):(int)(v-0.5f);}
static inline void fish_xy_fast(int cx,int cy,float lx,float ly,int dir,float cs,float sn,int *x,int *y){float fx=dir*lx;*x=cx+fish_round(fx*cs-ly*sn);*y=cy+fish_round(fx*sn+ly*cs);}
static void fish_line(int cx,int cy,float x1,float y1,float x2,float y2,int dir,float tilt,uint16_t c){float cs=cosf(tilt),sn=sinf(tilt);int ax,ay,bx,by;fish_xy_fast(cx,cy,x1,y1,dir,cs,sn,&ax,&ay);fish_xy_fast(cx,cy,x2,y2,dir,cs,sn,&bx,&by);ln(ax,ay,bx,by,c);}
static void fish_poly(int cx,int cy,int dir,float tilt,const float p[][2],int n,float scale,uint16_t fill,uint16_t edge){
    float cs=cosf(tilt),sn=sinf(tilt),ymin=10,ymax=-10;for(int i=0;i<n;i++){if(p[i][1]<ymin)ymin=p[i][1];if(p[i][1]>ymax)ymax=p[i][1];}
    int y0=(int)floorf(ymin*scale),y1=(int)ceilf(ymax*scale);float hit[20];
    for(int yy=y0;yy<=y1;yy++){float y=(float)yy/scale;int count=0;for(int i=0,j=n-1;i<n;j=i++){float ya=p[j][1],yb=p[i][1];if((ya<=y&&yb>y)||(yb<=y&&ya>y))hit[count++]=p[j][0]+(y-ya)*(p[i][0]-p[j][0])/(yb-ya);}for(int i=0;i<count;i++)for(int j=i+1;j<count;j++)if(hit[j]<hit[i]){float t=hit[i];hit[i]=hit[j];hit[j]=t;}for(int i=0;i+1<count;i+=2){int xa=(int)ceilf(hit[i]*scale),xb=(int)floorf(hit[i+1]*scale);for(int xx=xa;xx<=xb;xx++){int sx,sy;fish_xy_fast(cx,cy,(float)xx,(float)yy,dir,cs,sn,&sx,&sy);px(sx,sy,fill);}}}
    if(edge){for(int i=0;i<n;i++){int j=(i+1)%n;fish_line(cx,cy,p[i][0]*scale,p[i][1]*scale,p[j][0]*scale,p[j][1]*scale,dir,tilt,edge);}}
}
static void fish_ellipse(int cx,int cy,int dir,float tilt,float ox,float oy,float rx,float ry,float scale,uint16_t fill,uint16_t edge){float p[20][2];for(int i=0;i<20;i++){float a=i*.3141593f;p[i][0]=ox+rx*cosf(a);p[i][1]=oy+ry*sinf(a);}fish_poly(cx,cy,dir,tilt,p,20,scale,fill,edge);}
static void __attribute__((unused)) small_fish(int x,int y,uint16_t unused,int size,float phase,int dir,int species,float tilt){
    static const uint16_t body[15]={0xfdb0,0x3dff,0xfca0,0x9cf3,0xfbb0,0xd91f,0xe6b5,0x9d3a,0x55b5,0xb7f0,0x57df,0xadb5,0xfd50,0xfc80,0x249f};
    static const uint16_t edge[13]={0x9a20,0x12d5,0x8a60,0x4208,0x91e0,0x8015,0x7c92,0x39cf,0x2a91,0x6dc0,0x1b37,0x6a89,0xa900};
    static const uint16_t fin[15]={0xfaa0,0xf81f,0xfd00,0xc618,0xf5a0,0xe15f,0xd6b5,0x6b74,0xe13f,0x8e40,0x8fdf,0x9d13,0xfca0,0xfbe0,0xffe0};
    static const uint16_t light[13]={0xffdf,0xafff,0x07ff,0xe71c,0xffdf,0xff9f,0xffff,0xe71c,0xbfff,0xe7f0,0xdfff,0xef5f,0xffdf};
    static const float tail_rate[13]={2.4f,5.0f,3.0f,2.0f,2.2f,3.4f,2.8f,4.2f,5.4f,3.8f,4.3f,1.8f,3.0f};
    species%=13;if(species==10){dir=1;tilt=0;}else dir=dir<0?-1:1;
    float L=size*1.62f+16.0f,beat=sinf(phase*tail_rate[species])*(.045f*L+1.0f);
    static const float koi[][2]={{-.42f,0},{-.34f,-.22f},{-.12f,-.31f},{.20f,-.27f},{.43f,-.13f},{.50f,0},{.43f,.13f},{.20f,.27f},{-.12f,.31f},{-.34f,.22f}};
    static const float neon[][2]={{-.46f,0},{-.32f,-.10f},{-.06f,-.15f},{.24f,-.13f},{.48f,-.03f},{.48f,.03f},{.24f,.13f},{-.06f,.15f},{-.32f,.10f}};
    static const float mecha[][2]={{-.43f,-.02f},{-.30f,-.20f},{-.05f,-.23f},{.22f,-.17f},{.48f,-.04f},{.50f,.04f},{.22f,.17f},{-.05f,.23f},{-.30f,.20f}};
    static const float angel[][2]={{-.37f,0},{-.25f,-.30f},{.02f,-.49f},{.31f,-.27f},{.40f,-.06f},{.40f,.06f},{.31f,.27f},{.02f,.49f},{-.25f,.30f}};
    static const float gold[][2]={{-.42f,0},{-.34f,-.24f},{-.10f,-.38f},{.18f,-.35f},{.42f,-.20f},{.50f,0},{.42f,.20f},{.18f,.35f},{-.10f,.38f},{-.34f,.24f}};
    static const float betta[][2]={{-.42f,0},{-.30f,-.16f},{-.08f,-.24f},{.22f,-.18f},{.48f,-.04f},{.48f,.04f},{.22f,.18f},{-.08f,.24f},{-.30f,.16f}};
    static const float shark[][2]={{-.46f,0},{-.30f,-.15f},{-.02f,-.20f},{.24f,-.15f},{.44f,-.07f},{.52f,0},{.44f,.07f},{.24f,.15f},{-.02f,.20f},{-.30f,.15f}};
    static const float guppy[][2]={{-.37f,0},{-.24f,-.15f},{.02f,-.20f},{.30f,-.12f},{.48f,-.03f},{.48f,.03f},{.30f,.12f},{.02f,.20f},{-.24f,.15f}};
    float fan[][2]={{-.32f,0},{-.73f,-.34f+beat/L},{-.60f,-.06f+beat/L},{-.76f,0+beat/L},{-.60f,.06f+beat/L},{-.73f,.34f+beat/L},{-.32f,.08f}};
    float fork[][2]={{-.34f,0},{-.68f,-.25f+beat/L},{-.57f,-.03f+beat/L},{-.76f,0+beat/L},{-.57f,.03f+beat/L},{-.68f,.25f+beat/L},{-.34f,.05f}};
    float tailL=species==5||species==8?L*.95f:species==4?L*.68f:species==7?L*.48f:L*.72f;
    if(species==10){
        float dome[][2]={{-.34f,0},{-.31f,-.18f},{-.20f,-.31f},{0,-.36f},{.20f,-.31f},{.31f,-.18f},{.34f,0}};
        fish_poly(x,y,1,0,dome,7,L*.78f,body[10],edge[10]);
        fish_line(x,y,-.22f*L,.04f*L,.22f*L,.04f*L,1,0,light[10]);
        for(int i=0;i<5;i++){float sx=(-.24f+i*.12f)*L;float lastx=sx,lasty=.03f*L;for(int k=1;k<=5;k++){float yy=(.03f+k*.085f)*L,xx=sx+sinf(phase*1.3f+i*.8f+k*.65f)*L*.035f;fish_line(x,y,lastx,lasty,xx,yy,1,0,(k==5)?light[10]:fin[10]);lastx=xx;lasty=yy;}}
        fish_ellipse(x,y,1,0,.10f*L,-.22f*L,.045f*L,.035f*L,L,light[10],0);return;
    }
    if(species==11){
        for(int i=0;i<9;i++){float t=i/8.0f,yy=(.30f-t*.60f)*L,xx=(.10f+sinf(t*5.2f)*.12f)*L;fish_ellipse(x,y,dir,tilt,xx,yy,(.10f-t*.035f)*L,(.13f-t*.055f)*L,L,body[11],edge[11]);}
        fish_ellipse(x,y,dir,tilt,.18f*L,-.30f*L,.13f*L,.14f*L,L,body[11],edge[11]);fish_line(x,y,.25f*L,-.31f*L,.48f*L,-.35f*L,dir,tilt,light[11]);fish_ellipse(x,y,dir,tilt,.22f*L,-.34f*L,.025f*L,.025f*L,L,0xffff,0);fish_line(x,y,-.02f*L,.28f*L,-.16f*L,.20f*L,dir,tilt,fin[11]);return;
    }
    if(species==12){
        for(int i=0;i<7;i++){float t=i/6.0f,xx=(.34f-t*.72f)*L,yy=(.10f+sinf(t*3.0f)*.10f)*L;fish_ellipse(x,y,dir,tilt,xx,yy,(.10f-t*.035f)*L,(.12f-t*.04f)*L,L,body[12],edge[12]);if(i<6)fish_line(x,y,xx-.04f*L,yy-.08f*L,xx-.02f*L,yy+.08f*L,dir,tilt,light[12]);}
        fish_line(x,y,.32f*L,.02f*L,.53f*L,-.24f*L,dir,tilt,light[12]);fish_line(x,y,.32f*L,.02f*L,.48f*L,-.28f*L,dir,tilt,fin[12]);fish_poly(x,y,dir,tilt,fan,7,L*.75f,fin[12],edge[12]);return;
    }
    // Tail first, then species-specific body and fins.
    fish_poly(x,y,dir,tilt,(species==1||species==7)?fork:fan,7,tailL,fin[species],edge[species]);
    if(species==0)fish_poly(x,y,dir,tilt,koi,10,L,body[0],edge[0]);
    else if(species==1)fish_poly(x,y,dir,tilt,neon,9,L,body[1],edge[1]);
    else if(species==2)fish_poly(x,y,dir,tilt,mecha,9,L,body[2],edge[2]);
    else if(species==3)fish_poly(x,y,dir,tilt,angel,9,L,body[3],edge[3]);
    else if(species==4)fish_poly(x,y,dir,tilt,gold,10,L,body[4],edge[4]);
    else if(species==5)fish_poly(x,y,dir,tilt,betta,9,L,body[5],edge[5]);
    else if(species==6)fish_ellipse(x,y,dir,tilt,0,0,.34f*L,.34f*L,L,body[6],edge[6]);
    else if(species==7)fish_poly(x,y,dir,tilt,shark,10,L,body[7],edge[7]);
    else if(species==8)fish_poly(x,y,dir,tilt,guppy,9,L*.72f,body[8],edge[8]);
    else {for(int i=0;i<15;i++){float t=i/14.0f,xx=(-.50f+t)*L,yy=sinf(phase*1.4f-t*5.2f)*L*.12f,ry=(.14f-.055f*t)*L;fish_ellipse(x,y,dir,tilt,xx,yy,L*.075f,ry,L,body[9],edge[9]);fish_line(x,y,xx-.05f*L,yy-L*.035f,xx+.04f*L,yy-L*.02f,dir,tilt,light[9]);}fish_ellipse(x,y,dir,tilt,.46f*L,sinf(phase*1.4f-5.2f)*L*.12f,.075f*L,.075f*L,L,body[9],edge[9]);}
    // Decorative fins and species marks are deliberately larger than one pixel.
    if(species==3){float dorsal[][2]={{-.30f,-.22f},{-.08f,-.68f},{.22f,-.25f}},ventral[][2]={{-.28f,.22f},{-.05f,.66f},{.22f,.24f}};fish_poly(x,y,dir,tilt,dorsal,3,L,fin[3],edge[3]);fish_poly(x,y,dir,tilt,ventral,3,L,fin[3],edge[3]);for(int i=-1;i<=1;i++)fish_line(x,y,i*.15f*L,-.27f*L,i*.12f*L,.25f*L,dir,tilt,edge[3]);}
    else if(species==2){float dorsal[][2]={{-.18f,-.18f},{-.02f,-.39f},{.12f,-.20f}};fish_poly(x,y,dir,tilt,dorsal,3,L,fin[2],edge[2]);fish_poly(x,y,dir,tilt,(const float[][2]){{-.22f,-.13f},{-.04f,-.13f},{-.04f,.13f},{-.22f,.13f}},4,L,0x05ff,edge[2]);fish_poly(x,y,dir,tilt,(const float[][2]){{.02f,-.12f},{.18f,-.12f},{.18f,.12f},{.02f,.12f}},4,L,0x05ff,edge[2]);}
    else if(species==7){float dorsal[][2]={{-.18f,-.16f},{-.05f,-.48f},{.10f,-.16f}},ventral[][2]={{-.10f,.15f},{.02f,.34f},{.14f,.15f}};fish_poly(x,y,dir,tilt,dorsal,3,L,fin[7],edge[7]);fish_poly(x,y,dir,tilt,ventral,3,L,fin[7],edge[7]);for(int i=0;i<3;i++)fish_line(x,y,(.26f+i*.045f)*L,-.08f*L,(.24f+i*.045f)*L,.08f*L,dir,tilt,light[7]);}
    else if(species==6){for(int i=0;i<10;i++){float a=-2.55f+i*.57f,ox=cosf(a)*.34f*L,oy=sinf(a)*.34f*L;fish_line(x,y,ox,oy,ox+cosf(a)*.12f*L,oy+sinf(a)*.12f*L,dir,tilt,edge[6]);fish_ellipse(x,y,dir,tilt,cosf(a)*.20f*L,sinf(a)*.20f*L,L*.025f,L*.025f,L,edge[6],0);}}
    else if(species==5||species==8||species==4){float dorsal[][2]={{-.24f,-.18f},{-.08f,-.36f},{.16f,-.22f}};fish_poly(x,y,dir,tilt,dorsal,3,L,fin[species],edge[species]);}
    // Eye and gill position follow the pointed head.
    float eyeX=species==6?.22f:species==7?.36f:.33f,eyeY=-.06f;fish_ellipse(x,y,dir,tilt,eyeX*L,eyeY*L,L*.045f,L*.045f,L,0xffff,0);fish_ellipse(x,y,dir,tilt,(eyeX+.012f)*L,eyeY*L,L*.018f,L*.018f,L,0x0000,0);
    if(species==0){fish_ellipse(x,y,dir,tilt,-.12f*L,-.19f*L,.12f*L,.08f*L,L,light[0],0);fish_ellipse(x,y,dir,tilt,.12f*L,.17f*L,.10f*L,.06f*L,L,light[0],0);}
    if(species==1){fish_line(x,y,-.31f*L,.02f*L,.18f*L,.02f*L,dir,tilt,0xf81f);fish_line(x,y,-.23f*L,-.06f*L,.20f*L,-.06f*L,dir,tilt,light[1]);}
    if(species==4){fish_ellipse(x,y,dir,tilt,-.12f*L,.12f*L,.15f*L,.055f*L,L,light[4],0);}
    (void)unused;
}
static void fish_oval_fast(int cx,int cy,int rx,int ry,int dir,uint16_t color){if(rx<2)rx=2;if(ry<2)ry=2;for(int yy=-ry;yy<=ry;yy++){int xx=(int)(rx*sqrtf(1.0f-(float)(yy*yy)/(float)(ry*ry)));for(int x=-xx;x<=xx;x++)px(cx+dir*x,cy+yy,color);}}
static void fish_oval_outline(int cx,int cy,int rx,int ry,int dir,uint16_t color){for(int a=0;a<360;a+=12){float t=a*.0174533f;px(cx+dir*(int)(rx*cosf(t)),cy+(int)(ry*sinf(t)),color);}}
static void fish_tri_fast(int cx,int cy,int dir,int x0,int y0,int x1,int y1,int x2,int y2,uint16_t color){int miny=y0<y1?(y0<y2?y0:y2):(y1<y2?y1:y2),maxy=y0>y1?(y0>y2?y0:y2):(y1>y2?y1:y2);for(int y=miny;y<=maxy;y++){int xs[3],n=0;int ax[3]={x0,x1,x2},ay[3]={y0,y1,y2};for(int i=0,j=2;i<3;j=i++)if((ay[i]<=y&&ay[j]>y)||(ay[j]<=y&&ay[i]>y))xs[n++]=ax[i]+(int)(((int64_t)(y-ay[i])*(ax[j]-ax[i]))/(ay[j]-ay[i]));if(n==2){int lo=xs[0]<xs[1]?xs[0]:xs[1],hi=xs[0]>xs[1]?xs[0]:xs[1];for(int x=lo;x<=hi;x++)px(cx+dir*x,cy+y,color);}}}
static void sprite_draw(int cx,int cy,int sw,int sh,const uint16_t *rgb,const uint8_t *alpha,int dir,float scale){
    int dw=(int)(sw*scale+.5f),dh=(int)(sh*scale+.5f);if(dw<2||dh<2)return;
    int left=cx-dw/2,top=cy-dh/2;
    for(int oy=0;oy<dh;oy++){
        int sy=oy*sh/dh;if((unsigned)(top+oy)>=H)continue;
        for(int ox=0;ox<dw;ox++){
            int sx=ox*sw/dw;if(dir<0)sx=sw-1-sx;
            int i=sy*sw+sx;uint8_t a=alpha[i];if(a<18)continue;
            if(a>242)px(left+ox,top+oy,rgb[i]);else px_blend(left+ox,top+oy,rgb[i],a);
        }
    }
}
static void sprite_draw_swim(int cx,int cy,int sw,int sh,const uint16_t *rgb,const uint8_t *alpha,int dir,float scale,float phase){
    int dw=(int)(sw*scale+.5f),dh=(int)(sh*scale+.5f);if(dw<2||dh<2)return;
    int left=cx-dw/2,top=cy-dh/2,tail_shift[64]={0};
    for(int sx=0;sx<sw&&sx<64;sx++){float weight=sx<sw*.46f?(sw*.46f-sx)/(sw*.46f):0.0f;tail_shift[sx]=(int)(sinf(phase*5.4f+sx*.19f)*weight*4.2f*scale);}
    for(int oy=0;oy<dh;oy++){
        int sy=oy*sh/dh;
        for(int ox=0;ox<dw;ox++){
            int sx=ox*sw/dw;if(dir<0)sx=sw-1-sx;
            int dy=top+oy+((sx<64)?tail_shift[sx]:0);if((unsigned)(left+ox)>=W||(unsigned)dy>=H)continue;
            int i=sy*sw+sx;uint8_t a=alpha[i];if(a<18)continue;
            if(a>242)px(left+ox,dy,rgb[i]);else px_blend(left+ox,dy,rgb[i],a);
        }
    }
}
static void small_fish_fast(int x,int y,int size,float phase,int dir,int species){
    species%=15;dir=dir<0?-1:1;
    float sprite_scale=(.62f+(float)size/90.0f)*1.20f;
    int bob=(int)(2.0f*sinf(phase*2.8f));
    sprite_draw_swim(x,y+bob,CF_FISH_W,CF_FISH_H,cf_fish_rgb[species],cf_fish_alpha[species],dir,sprite_scale,phase);
    return;
    int len=size+16,rx=len/3,ry=len/6;
    if(species==3){rx=len/4;ry=len/3;}
    if(species==14){rx=len/3;ry=len/5;}
    int beat=(int)(sinf(phase*4.2f)*(2+size/7));
    uint16_t body,fin,shine,dark;
    if(species==13){body=col(246,112,24);fin=col(239,74,35);shine=col(255,222,173);dark=col(32,29,36);}
    else if(species==14){body=col(35,133,244);fin=col(255,215,30);shine=col(126,222,255);dark=col(13,31,82);}
    else if(species==3){body=col(250,188,50);fin=col(40,133,202);shine=col(255,231,137);dark=col(26,48,91);}
    else {static const uint16_t palette[12]={0xfdb0,0x3dff,0xfca0,0xfbb0,0xd91f,0xe6b5,0x9d3a,0x55b5,0xb7f0,0xfd50,0xfc80,0x249f};body=palette[species%12];fin=col(62,194,223);shine=col(208,247,255);dark=col(20,38,58);}
    int tail_len=species==14?len/2:len/3;
    fish_tri_fast(x,y,dir,-rx+2,0,-rx-tail_len,-ry/2-beat,-rx-tail_len,ry/2-beat,fin);
    fish_line(x,y,-rx+1,0,-rx-tail_len,-ry/2-beat,dir,0,dark);
    fish_line(x,y,-rx+1,0,-rx-tail_len,ry/2-beat,dir,0,dark);
    if(species==3){
        fish_tri_fast(x,y,dir,-rx/2,-ry+3,0,-ry*2,rx/2,-ry+3,fin);
        fish_tri_fast(x,y,dir,-rx/2,ry-3,0,ry*2,rx/2,ry-3,fin);
        for(int i=-1;i<=1;i++)fish_line(x,y,i*rx*.20f,-ry*.65f,i*rx*.16f,ry*.65f,dir,0,dark);
    }else{
        fish_tri_fast(x,y,dir,-rx/2,-ry+2,0,-ry-(species==14?5:4),rx/2,-ry+2,fin);
        fish_tri_fast(x,y,dir,-rx/4,ry-1,rx/4,ry+4,rx/2,ry-1,fin);
    }
    fish_oval_fast(x,y,rx,ry,dir,body);
    fish_oval_outline(x,y,rx,ry,dir,dark);
    fish_oval_fast(x-dir*rx/5,y-ry/2,rx/2,ry/4,dir,shine);
    fish_line(x,y,-rx/2,ry/2,rx/3,ry/2,dir,0,col(255,205,151));
    int fin_swing=(int)(sinf(phase*3.2f)*2);
    fish_tri_fast(x,y,dir,rx/6,-1,rx/2,fin_swing-ry/2,rx/2,fin_swing+ry/2,shine);
    fish_line(x,y,rx/3,-ry/3,rx/3,ry/3,dir,0,dark);
    fish_line(x,y,rx/3+2,-ry/3,rx/3+2,ry/3,dir,0,shine);
    if(species==13){
        for(int band=-1;band<=1;band++){int bx=band*rx/2;fish_line(x,y,bx,-ry+3,bx,ry-3,dir,0,dark);fish_line(x,y,bx-dir,-ry+4,bx-dir,ry-4,dir,0,shine);fish_line(x,y,bx+dir,-ry+4,bx+dir,ry-4,dir,0,shine);}
        fish_tri_fast(x,y,dir,-rx/2,ry-1,-rx/3,ry+4,0,ry-1,shine);
    }else if(species==14){
        fish_line(x,y,-rx/3,-ry/2,0,-ry/3,dir,0,dark);fish_line(x,y,0,-ry/3,rx/3,-ry/2,dir,0,dark);
        fish_tri_fast(x,y,dir,-rx-tail_len+2,-ry/4,-rx-tail_len/2,0,-rx-tail_len+2,ry/4,col(255,229,40));
        for(int i=-1;i<=1;i++)fish_line(x,y,-rx/3,i*2,rx/4,i*2,dir,0,shine);
    }else if(species==3){
        for(int band=-1;band<=1;band++){int bx=band*rx/2;fish_line(x,y,bx,-ry+3,bx,ry-3,dir,0,dark);}
        fish_line(x,y,-rx/2,-ry+2,rx/2,-ry+2,dir,0,shine);
    }
    int eye_x=x+dir*(rx*2/3),eye_y=y-ry/4;
    circ(eye_x,eye_y,3,0xffff,1);circ(eye_x,eye_y,1,0x0000,1);px(eye_x-dir,eye_y-1,0xffff);
}
static void small_creature_fast(int x,int y,int size,float phase,int dir,int species){float sprite_scale=(.62f+(float)size/90.0f)*1.20f;int bob=(int)(2.0f*sinf(phase*2.8f));if(species==10){sprite_scale*=1.0f+.10f*sinf(phase*3.0f);sprite_draw(x,y+bob,CF_FISH_W,CF_FISH_H,cf_fish_rgb[species],cf_fish_alpha[species],dir,sprite_scale);}else sprite_draw_swim(x,y+bob,CF_FISH_W,CF_FISH_H,cf_fish_rgb[species],cf_fish_alpha[species],dir,sprite_scale,phase);}
static void aquarium_step(float dt){
    int sx=0,sy=0,sn=0;
    for(int i=0;i<6;i++) if(flakes[i].active){
        flakes[i].y+=(1+(i&1))*dt; flakes[i].x+=sinf(anim_frame*.08f+i)*.7f*dt;
        if(flakes[i].y>208) flakes[i].active=0; else {sx+=(int)flakes[i].x;sy+=(int)flakes[i].y;sn++;}
    }
    if(sn){feed_x=sx/sn;feed_y=sy/sn;} else if(feed_timer>0)feed_timer=0;
    if(feed_timer>0)feed_timer-=dt;
    if(scatter_timer>0)scatter_timer-=dt;
    if(tap_timer>0)tap_timer-=dt;
    if(couple_timer>0)couple_timer-=dt;
    if(friend_timer>0)friend_timer-=dt;
    for(int f=0;f<4;f++){
        fish_agent_t *a=&fish_agents[f];int sp=fish_species[f];if(sp>=15)continue;
        if(a->entering==1){a->vx=0;a->vy+=.30f*dt;if(a->vy>4.2f)a->vy=4.2f;a->y+=a->vy*dt;if(a->y>=a->entry_target){a->y=a->entry_target;a->entering=2;a->entry_timer=14.0f;a->vx=0;a->vy=0;entry_splashes[f].x=(int)a->x;entry_splashes[f].y=(int)a->y;entry_splashes[f].dir=a->entry_dir;entry_splashes[f].age=0;entry_splashes[f].active=1;}a->phase+=.11f*dt;continue;}
        if(a->entering==2){a->entry_timer-=dt;if(a->entry_timer>6.0f){a->vx=sinf(anim_frame*.82f+f)*.75f;a->vy=0;a->x+=a->vx*dt;a->y=a->entry_target+sinf(anim_frame*.95f+f)*2.4f;a->phase+=.82f*dt;}else{float kick=a->entry_timer>0?a->entry_timer/6.0f:0.0f;a->vx=(float)a->entry_dir*(1.45f+3.1f*kick);a->vy=-1.2f*sinf((6.0f-a->entry_timer)*1.7f);a->x+=a->vx*dt;a->y=a->entry_target+sinf(anim_frame*.95f+f)*2.4f;a->phase+=1.05f*dt;}if(a->entry_timer<=0){a->entering=0;a->speed_scale=1.55f;a->speed_goal=1.55f;a->speed_timer=25.0f;a->heading=atan2f(a->vy,a->vx);}continue;}
        if(a->speed_scale<.1f){a->speed_scale=.7f;a->speed_goal=.7f;}
        if(a->turn_timer<=0){
            if(a->heading==0.0f)a->heading=(float)(rand()%6283)/1000.0f;
            else {float turn=((int)(rand()%2001)-1000)/1000.0f;a->heading+=turn*(rand()%5==0?1.35f:.72f);}
            if(a->heading>6.2832f)a->heading-=6.2832f;
            if(a->heading<0)a->heading+=6.2832f;
            a->turn_timer=(float)(sp==10?35+rand()%65:12+rand()%42);
        }
        a->turn_timer-=dt;
        if(a->speed_timer<=0){
            a->speed_timer=(float)(35+rand()%125);
            int roll=rand()%7;
            a->speed_goal=roll==0?1.70f:.40f+(float)(rand()%105)/100.0f;
        }
        a->speed_timer-=dt;
        a->speed_scale+=(a->speed_goal-a->speed_scale)*(.035f*dt);
        float wave=.66f+.34f*sinf(anim_frame*(.019f+.006f*a->speed)+a->phase*1.7f);
        float swim=species_speed[sp]*(.62f+a->speed*.23f)*a->speed_scale*wave;
        if(sp==10)swim*=.72f; // Jellyfish drift slower than the fish.
        float desired_x=cosf(a->heading)*swim,desired_y=sinf(a->heading)*swim;
        float sway=sinf(a->phase*1.4f)*swim*(sp==10?.10f:.16f);
        desired_x-=sinf(a->heading)*sway;
        desired_y+=cosf(a->heading)*sway;
        // Soft edge current brings each animal back into the whole tank before it clips.
        float wall=28.0f;
        if(a->x<wall)desired_x+=(wall-a->x)*.045f;
        if(a->x>W-wall)desired_x-=(a->x-(W-wall))*.045f;
        if(a->y<wall)desired_y+=(wall-a->y)*.045f;
        if(a->y>H-wall)desired_y-=(a->y-(H-wall))*.045f;
        // Keep a little personal space between swimmers.
        for(int other=0;other<4;other++)if(other!=f&&fish_species[other]<15){float ox=a->x-fish_agents[other].x,oy=a->y-fish_agents[other].y,d2=ox*ox+oy*oy;float near=17.0f+(a->size+fish_agents[other].size)*.68f;if(d2<near*near){float inv=1.0f/(sqrtf(d2)+.1f),push=(near-1.0f/inv)*.055f;desired_x+=ox*inv*push;desired_y+=oy*inv*push;}}
        if(couple_timer>0){float mate_x=f<2?88.0f:152.0f;desired_x+=(mate_x-a->x)*.006f;desired_y+=(104.0f-a->y)*.004f;}
        if(friend_timer>0){desired_x+=(120.0f-a->x)*.004f;desired_y+=(120.0f-a->y)*.003f;}
        int best=-1;float bd=1000000.0f;for(int i=0;i<6;i++)if(flakes[i].active){float fx=flakes[i].x-a->x,fy=flakes[i].y-a->y,d=fx*fx+fy*fy;if(d<bd){bd=d;best=i;}}
        if(best>=0){float fx=flakes[best].x-a->x,fy=flakes[best].y-a->y,d=sqrtf(bd);if(d>1){desired_x+=fx/d*swim*1.35f;desired_y+=fy/d*swim*1.35f;}if(d<a->size+5){flakes[best].active=0;feed_timer=85;}}
        if(scatter_timer>0){float fx=a->x-tap_x,fy=a->y-tap_y,d2=fx*fx+fy*fy;if(d2>1){float inv=1.0f/(sqrtf(d2)+1.0f);desired_x+=fx*inv*swim*1.4f;desired_y+=fy*inv*swim;}}
        float turn=sp==10?.045f:.105f,blend=dt>=1.0f?turn:dt*turn;
        a->vx+=(desired_x-a->vx)*blend;a->vy+=(desired_y-a->vy)*blend;
        float vmax=sp==10?.58f:species_speed[sp]*(.62f+a->speed*.23f)*1.75f;
        if(a->vx>vmax)a->vx=vmax;
        if(a->vx< -vmax)a->vx=-vmax;
        if(a->vy>vmax*.82f)a->vy=vmax*.82f;
        if(a->vy< -vmax*.82f)a->vy=-vmax*.82f;
        a->x+=a->vx*dt;a->y+=a->vy*dt;
        float edge=15+(a->size>16?7:0);
        if(a->entering){if(a->x>=edge&&a->x<=W-edge)a->entering=0;else{if(a->x< -a->size)a->x=-a->size;if(a->x>W+a->size)a->x=W+a->size;}}
        if(!a->entering&&a->x<edge){a->x=edge;a->vx=fabsf(a->vx);a->heading=atan2f(sinf(a->heading),fabsf(cosf(a->heading)));}
        if(!a->entering&&a->x>W-edge){a->x=W-edge;a->vx=-fabsf(a->vx);a->heading=atan2f(sinf(a->heading),-fabsf(cosf(a->heading)));}
        if(a->y<edge){a->y=edge;a->vy=fabsf(a->vy);a->heading=atan2f(fabsf(sinf(a->heading)),cosf(a->heading));}
        if(a->y>H-edge){a->y=H-edge;a->vy=-fabsf(a->vy);a->heading=atan2f(-fabsf(sinf(a->heading)),cosf(a->heading));}
        a->phase+=(.045f+swim*.022f)*dt;
    }
}
static void turtle(int x,int y,int dir,int phase){float s=.54f+.035f*sinf(phase*.12f);sprite_draw(x,y,CF_FISH_W,CF_FISH_H,cf_env_rgb[1],cf_env_alpha[1],dir,s);}
static void crab(int x,int y,int phase,int dir){int bob=(int)sinf(phase*.18f);sprite_draw(x,y+bob,CF_FISH_W,CF_FISH_H,cf_env_rgb[0],cf_env_alpha[0],dir,.68f);}
static void shrimp(int x,int y,int dir,int phase){float kick=(phase%105)<9?.08f:0.0f;sprite_draw(x,y,CF_FISH_W,CF_FISH_H,cf_env_rgb[2],cf_env_alpha[2],dir,.61f+kick);}
static void seaweed(int x,int y,int phase,int kind,float scale){float sway=.015f*sinf(phase*.04f+x*.06f);sprite_draw(x,y,CF_FISH_W,CF_FISH_H,cf_env_rgb[kind],cf_env_alpha[kind],sway<0?-1:1,scale);}
static void render_fireworks(uint16_t cyan,uint16_t pink,uint16_t gold,uint16_t blue){uint16_t skyline=col(5,9,23),edge=col(21,83,113);for(int i=0;i<38;i++){int x=(i*67+19)%W,y=20+(i*43)%144;if((frame_no+i*3)%31<2)circ(x,y,1,cyan,1);else px(x,y,blue);}int bx[8]={0,27,58,91,124,154,184,211},bw[8]={25,28,30,32,31,29,27,29},bh[8]={30,47,27,41,34,52,31,39};for(int b=0;b<8;b++){int top=204-bh[b];box(bx[b],top,bw[b],bh[b],skyline,1);for(int x=bx[b]+2;x<bx[b]+bw[b]-2;x+=6)px(x,top,edge);for(int y=top+6;y<204;y+=9)for(int x=bx[b]+4;x<bx[b]+bw[b]-3;x+=7)if(((x+y+b+frame_no/9)%5)==0)px(x,y,(b&1)?col(35,92,128):col(112,36,119));}for(int x=0;x<W;x+=20){ln(x,204,120+(x-120)*2,239,col(10,40,64));}for(int y=213;y<240;y+=8)ln(0,y,W-1,y,col(8,32,54));
 for(int k=0;k<3;k++){int p=(frame_no+k*41)%120,x=42+k*78,burst_y=61+(k%2)*26;uint16_t c=k==0?cyan:k==1?pink:gold,dim=k==0?col(0,94,125):k==1?col(92,25,117):col(115,70,14);if(p<36){int y=235-p*4;ln(x,y+24,x,y,c);for(int t=1;t<5;t++)px(x+((t&1)?1:-1),y+t*5,dim);circ(x,y,3,0xffff,1);ln(x-3,y+4,x+3,y+4,c);}else{int age=p-36;if(age<80){float grow=age<14?age*.42f:5.88f+(age-14)*.82f;float fade=age<58?1.0f:(80-age)/22.0f;uint16_t spark=fade>.7f?0xffff:c;for(int i=0;i<28;i++){float a=i*.2244f+k*.09f;float speed=1.0f+(i%5)*.055f;float r=grow*speed;float fall=k==2?age*age*.018f:age*age*.009f;int ex=x+(int)(r*cosf(a)),ey=burst_y+(int)(r*sinf(a)+fall);if(k==1){float ring=grow*.72f;ex=x+(int)(ring*cosf(a));ey=burst_y+(int)(ring*sinf(a))+age*age/80;}if(k==2)ex+= (int)(age*.11f*sinf(a*3));int px0=x,py0=burst_y;for(int t=4;t>=0;t--){float rr=r-t*4.0f;if(rr<0)rr=0;int tx=x+(int)(rr*cosf(a)),ty=burst_y+(int)(rr*sinf(a)+fall-t*t);if(k==1){float ring=grow*.72f-t*3;tx=x+(int)(ring*cosf(a));ty=burst_y+(int)(ring*sinf(a))+age*age/80;}if(k==2){ty+=(int)(t*t*.7f);tx+=(int)(age*.11f*sinf(a*3));}uint16_t tc=t==0?spark:dim;if(t==4){px0=tx;py0=ty;}else ln(px0,py0,tx,ty,tc);px0=tx;py0=ty;}if(age%3==0||i%3==0)circ(ex,ey,age<10?2:1,spark,1);}circ(x,burst_y,age<5?5:2,age<9?0xffff:c,1);if(k==0&&age>18&&age<48){int rr=(age-18)*2;for(int i=0;i<16;i++){float a=i*.3927f;circ(x+(int)(rr*cosf(a)),burst_y+(int)(rr*sinf(a)),1,pink,1);}}}}}
 for(int i=0;i<24;i++){int x=(i*37+frame_no/2)%W,y=207+(i*13)%31;uint16_t r=(i&1)?col(12,62,91):col(69,22,94);if((frame_no+i*7)%29<8)ln(x,y,x,y+3+(i%5),r);}}
static void render_heart(void){float s1=sinf(frame_no*.22f),s2=sinf(frame_no*.22f-.58f);if(s1<0)s1=0;if(s2<0)s2=0;float pulse=.91f+.15f*powf(s1,10)+.065f*powf(s2,14),angle=.12f*sinf(frame_no*.018f),ca=cosf(angle),sa=sinf(angle);for(int iy=0;iy<29;iy++){float y=-1.12f+iy*.08f;for(int ix=0;ix<31;ix++){float x=-1.20f+ix*.08f,a=x*x+y*y-1.0f;if(a*a*a>x*x*y*y*y)continue;float xx=x*ca-y*sa,yy=x*sa+y*ca;int sx=120+(int)(xx*pulse*81),sy=119-(int)(yy*pulse*80);for(int z=-1;z<=1;z++){int px0=sx+z*(int)(2.2f*sinf(angle*2.0f+iy*.16f)),py0=sy+z;uint16_t c;if((ix+iy+frame_no/3+z)&15)c=(iy>19)?col(255,73,148):col(255,117,188);else c=col(255,207,231);circ(px0,py0,((ix+iy+z)&3)==0?2:1,z==0?c:col(154,35,107),1);}}}for(int i=0;i<30;i++){float t=i*.20944f;float x=16*sinf(t)*sinf(t)*sinf(t),y=13*cosf(t)-5*cosf(2*t)-2*cosf(3*t)-cosf(4*t);int sx=120+(int)(x*pulse*5.0f),sy=119-(int)(y*pulse*5.0f);if((i+frame_no/2)%3==0)circ(sx,sy,2,col(255,203,232),1);}for(int i=0;i<20;i++){float a=i*2.39996f+frame_no*.018f;int r=94+(i%3)*8,x=120+(int)(r*cosf(a)),y=120+(int)(r*.85f*sinf(a));if((i+frame_no/4)%5==0)circ(x,y,1,col(255,101,185),1);}}
static void render(void){uint16_t cyan=col(0,245,215),blue=col(0,48,70),pink=col(220,35,255),gold=col(255,195,45);uint16_t top=scene_id==SCENE_FISH?col(2,22,38):scene_id==SCENE_POMODORO?col(12,23,42):scene_id==SCENE_FIREWORKS?col(15,12,37):col(24,8,37);uint16_t bottom=scene_id==SCENE_FISH?col(3,50,65):scene_id==SCENE_POMODORO?col(24,39,64):scene_id==SCENE_FIREWORKS?col(43,16,59):col(54,12,66);if(scene_id==SCENE_FISH){memset(fb,0,FB_W*FB_H);}else{for(int y=0;y<FB_H;y++){uint8_t t=(uint8_t)(y*255/(FB_H-1));uint8_t r0=(top>>11)&31,g0=(top>>5)&63,b0=top&31,r1=(bottom>>11)&31,g1=(bottom>>5)&63,b1=bottom&31;uint16_t c=(uint16_t)((((r0+(r1-r0)*t/255)&31)<<11)|(((g0+(g1-g0)*t/255)&63)<<5)|((b0+(b1-b0)*t/255)&31));for(int x=0;x<FB_W;x++)px(x,y,c);}}
 if(scene_id==SCENE_MENU){box(25,46,78,62,blue,0);box(137,46,78,62,blue,0);box(25,132,78,62,blue,0);box(137,132,78,62,blue,0);draw_fish(64,77);circ(176,77,23,cyan,0);ln(176,77,176,60,cyan);ln(176,77,190,84,cyan);for(int i=0;i<8;i++){float a=i*.785f;int x=64+(int)(26*cosf(a)),y=163+(int)(26*sinf(a));ln(64,163,x,y,gold);circ(x,y,2,gold,1);}for(int i=0;i<80;i++){float a=i*.25f+frame_no*.025f;px(176+(int)(22*sinf(a)*sinf(a)*sinf(a)),163-(int)(18*cosf(a)),pink);}for(int i=0;i<12;i++)px((i*43+12)%W,(i*67+20)%H,blue);}
 else if(scene_id==SCENE_FISH){
 for(int beam=0;beam<3;beam++){int bx=48+beam*72,wig=(int)(4*sinf(frame_no*.018f+beam));for(int y=10;y<94;y+=8){int x=bx+wig*y/94;if((y+frame_no/8+beam*13)%24<8)px(x,y,col(0,35,48));}}
 static const int plant_x[4]={17,42,206,228},plant_y[4]={226,232,226,232};static const float plant_s[4]={.78f,.62f,.78f,.62f};for(int p=0;p<seaweed_count;p++)seaweed(plant_x[p],plant_y[p],frame_no+p*9,3,plant_s[p]);
 sprite_draw(80,224,CF_FISH_W,CF_FISH_H,cf_env_rgb[4],cf_env_alpha[4],1,.78f);
 sprite_draw(145,233,CF_FISH_W,CF_FISH_H,cf_env_rgb[5],cf_env_alpha[5],1,.48f);
 sprite_draw(211,230,CF_FISH_W,CF_FISH_H,cf_env_rgb[6],cf_env_alpha[6],1,.57f);
 for(int i=0;i<8;i++){int stream=i%3,rise=(frame_no*(1+i%2)+i*31)%186;int cy=231-rise;int cx=72+stream*8+(int)(sinf(rise*.045f+stream*1.1f+i*.4f)*(1+rise/48));float bs=.20f+rise*.00055f;if(cy>16)sprite_draw(cx,cy,CF_FISH_W,CF_FISH_H,cf_env_rgb[7],cf_env_alpha[7],1,bs);}
 for(int i=0;i<12;i++){int sx=(i*47+frame_no/10)%W,sy=28+(i*29)%124;if((frame_no+i*11)%43<2)px(sx,sy,col(48,137,157));}
 for(int i=0;i<4;i++){int sp=fish_species[i];if(sp>=15)continue;if(sp>=10&&sp<=12)small_creature_fast((int)fish_agents[i].x,(int)fish_agents[i].y,fish_agents[i].size,fish_agents[i].phase,fish_agents[i].entering?fish_agents[i].entry_dir:(fish_agents[i].vx>=0?1:-1),sp);else small_fish_fast((int)fish_agents[i].x,(int)fish_agents[i].y,fish_agents[i].size,fish_agents[i].phase,fish_agents[i].entering?fish_agents[i].entry_dir:(fish_agents[i].vx>=0?1:-1),sp);}
 float at=frame_no*.0055f;int tx=120+(int)(82*sinf(at)),td=cosf(at)>=0?1:-1;if(bio_flags&1)turtle(tx,178+(int)(10*sinf(at*.72f)),td,frame_no);
 int walk=(frame_no/4)%160,crab_x=walk<80?35+2*walk:195-2*(walk-80);if(bio_flags&2)crab(crab_x,220,frame_no,walk<80?1:-1);
 int phase=frame_no%105;float as=frame_no*.008f;int burst=(phase<9)?(9-phase)*2:0;int sx=119+(int)(42*sinf(as))-burst,sd=cosf(as)>=0?1:-1;if(bio_flags&4)shrimp(sx,218+(int)(2*sinf(as*1.8f)),sd,frame_no);
 for(int x=0;x<W;x+=8){int yy=237+(int)(sinf(x*.09f)*1.0f);box(x,yy,3,2,col(96,123,112),1);if(x%24==0)px(x+4,yy-2,col(144,156,127));}
}else if(scene_id==SCENE_POMODORO){circ(120,120,104,cyan,0);circ(120,120,97,blue,0);for(int i=0;i<60;i++){float a=(-90+i*6)*.0174533f;int x=120+(int)(92*cosf(a)),y=120+(int)(92*sinf(a));if(i%5==0)circ(x,y,2,cyan,1);}int sweep=timer_state==TIMER_RUNNING?frame_no%60:timer_state==TIMER_DONE?60:0;for(int i=0;i<sweep;i++){float a=(-90+i*6)*.0174533f;int x=120+(int)(101*cosf(a)),y=120+(int)(101*sinf(a));circ(x,y,2,gold,1);}circ(120,120,43,col(30,53,77),1);for(int i=0;i<timer_state+2;i++)box(96+i*11,181,5,13,cyan,1);}
 else if(scene_id==SCENE_FIREWORKS){render_fireworks(cyan,pink,gold,blue);}
 else {render_heart();}
}
static void render_clock(void){
    static const uint8_t digit[11][7]={
        {14,17,19,21,25,17,14},{4,12,4,4,4,4,14},{14,17,1,2,4,8,31},
        {30,1,1,14,1,1,30},{2,6,10,18,31,2,2},{31,16,16,30,1,1,30},
        {14,16,16,30,17,17,14},{31,1,2,4,8,8,8},{14,17,17,14,17,17,14},
        {14,17,17,15,1,1,14},{0,0,4,4,0,4,4}
    };
    if(!clock_valid||!clock_visible)return;
    uint32_t hh=(clock_seconds/3600)%24,mm=(clock_seconds/60)%60;
    char text[6]={(char)('0'+hh/10),(char)('0'+hh%10),':',(char)('0'+mm/10),(char)('0'+mm%10),0};
    const int scale=8,gap=2,advance=5*scale+gap,total=5*advance-gap,left=(W-total)/2,top=92;
    uint16_t ink=col(112,157,166);
    for(int k=0;k<5;k++){
        int id=text[k]==':'?10:text[k]-'0';
        int gx=left+k*advance;
        for(int gy=0;gy<7;gy++)for(int x=0;x<5;x++)if(digit[id][gy]&(1<<(4-x)))
            for(int sy=0;sy<scale;sy++)for(int sx=0;sx<scale;sx++){
                px_blend(gx+x*scale+sx,top+gy*scale+sy,ink,26);
            }
    }
}
static void render_entry_splashes(void){uint16_t foam=col(139,239,245),deep=col(38,164,191),glint=col(218,255,249);for(int n=0;n<4;n++){entry_splash_t *s=&entry_splashes[n];if(!s->active)continue;int a=s->age++;int spread=1+a/2;for(int k=0;k<5;k++){int side=(k&1)?1:-1;int lift=(a*(1+(k%3)))/3;int x=s->x+side*(3+k*2+spread/2);int y=s->y-lift+((k%2)?1:0);if((k+a)%3==0)circ(x,y,1,glint,1);else px(x,y,foam);if(k<3&&a<9)ln(s->x+side*(k+1),s->y-1,s->x+side*(k+2+spread/2),y,deep);}if(a<15){int r=1+a/5;circ(s->x,s->y+2,r,deep,0);if(a>4)circ(s->x,s->y+2,r-1,foam,0);}if(a%4==0&&a<18)circ(s->x+s->dir*(2+a/3),s->y-4-a/2,1,glint,1);if(s->age>=20)s->active=0;}}
static void render_interactions(void){if(scene_id!=SCENE_FISH)return;uint16_t food=col(255,213,114),bubble=col(104,224,245);render_entry_splashes();for(int i=0;i<6;i++)if(flakes[i].active){int x=(int)flakes[i].x+(int)(2*sinf(anim_frame*.08f+i)),y=(int)flakes[i].y;circ(x,y,2,food,1);px(x-1,y-1,0xffff);px(x,y-4,col(255,158,94));}if(tap_timer>0){int age=(int)(28-tap_timer);circ(tap_x,tap_y,5+age*3,bubble,0);circ(tap_x,tap_y,2+age*2,col(30,127,174),0);}if(scatter_timer>0){int age=(int)(26-scatter_timer);for(int i=0;i<8;i++){float a=i*.7854f+anim_frame*.04f;int x=tap_x+(int)((8+age*2)*cosf(a)),y=tap_y+(int)((8+age*2)*sinf(a));circ(x,y,1+(i%2),bubble,0);}}if(couple_timer>0){int pulse=(int)(2*sinf(anim_frame*.12f));uint16_t pink=col(255,128,190);circ(116,63+pulse,3,pink,1);circ(124,63+pulse,3,pink,1);ln(114,65+pulse,120,72+pulse,pink);ln(126,65+pulse,120,72+pulse,pink);small_fish_fast(87,91,8,anim_frame*.16f,1,1);small_fish_fast(153,91,8,anim_frame*.16f,-1,1);}if(friend_timer>0){for(int i=0;i<6;i++){float a=anim_frame*.05f+i*1.0472f;int x=120+(int)(26*cosf(a)),y=123+(int)(17*sinf(a));circ(x,y,2,bubble,0);}}}
static void save(void){nvs_handle_t h;if(nvs_open("cyber",NVS_READWRITE,&h)==ESP_OK){nvs_set_u16(h,"tomato",tomatoes);nvs_set_u16(h,"fish",fish_count);nvs_commit(h);nvs_close(h);}}
static void status_packet(uint8_t p[10]){p[0]=scene_id;p[1]=timer_state;p[2]=timer_remaining;p[3]=timer_remaining>>8;p[4]=timer_remaining>>16;p[5]=timer_remaining>>24;p[6]=tomatoes;p[7]=tomatoes>>8;p[8]=fish_count;p[9]=fish_count>>8;}
static void notify(void){if(ble_conn==BLE_HS_CONN_HANDLE_NONE)return;uint8_t p[10];status_packet(p);struct os_mbuf *m=ble_hs_mbuf_from_flat(p,10);if(m)ble_gatts_notify_custom(ble_conn,status_handle,m);}
static void wifi_chunk(char *dst,size_t cap,const uint8_t *p,uint16_t n){if(n<3)return;size_t off=p[1],total=p[2],len=n-3;if(total>=cap||off>total||len>total-off)return;if(off==0)memset(dst,0,cap);memcpy(dst+off,p+3,len);dst[total]=0;}
static void on_time_sync(struct timeval *tv){(void)tv;setenv("TZ","CST-8",1);tzset();time_t now=time(NULL);struct tm local;localtime_r(&now,&local);clock_seconds=(uint32_t)(local.tm_hour*3600+local.tm_min*60+local.tm_sec);clock_mark_us=esp_timer_get_time();clock_valid=1;nvs_handle_t h;if(nvs_open("cyber",NVS_READWRITE,&h)==ESP_OK){nvs_set_u32(h,"clock",clock_seconds);nvs_commit(h);nvs_close(h);}ESP_LOGI(TAG,"Wi-Fi time synchronized");}
static void wifi_event(void *arg,esp_event_base_t base,int32_t id,void *data){(void)arg;(void)data;if(base==WIFI_EVENT&&id==WIFI_EVENT_STA_START)esp_wifi_connect();else if(base==WIFI_EVENT&&id==WIFI_EVENT_STA_DISCONNECTED)esp_wifi_connect();else if(base==IP_EVENT&&id==IP_EVENT_STA_GOT_IP&&!sntp_started){setenv("TZ","CST-8",1);tzset();esp_sntp_setoperatingmode(SNTP_OPMODE_POLL);esp_sntp_setservername(0,"pool.ntp.org");esp_sntp_set_time_sync_notification_cb(on_time_sync);esp_sntp_init();sntp_started=1;}}
static void wifi_connect_saved(void){if(!wifi_ssid[0]){ESP_LOGW(TAG,"No Wi-Fi SSID configured");return;}esp_err_t e=esp_netif_init();if(e!=ESP_OK&&e!=ESP_ERR_INVALID_STATE){ESP_LOGE(TAG,"esp_netif_init failed: %s",esp_err_to_name(e));return;}e=esp_event_loop_create_default();if(e!=ESP_OK&&e!=ESP_ERR_INVALID_STATE){ESP_LOGE(TAG,"event loop failed: %s",esp_err_to_name(e));return;}wifi_config_t cfg={0};memcpy(cfg.sta.ssid,wifi_ssid,strlen(wifi_ssid));memcpy(cfg.sta.password,wifi_pass,strlen(wifi_pass));cfg.sta.threshold.authmode=WIFI_AUTH_WPA2_PSK;if(!wifi_started){esp_netif_create_default_wifi_sta();wifi_init_config_t init=WIFI_INIT_CONFIG_DEFAULT();if(esp_wifi_init(&init)!=ESP_OK)return;esp_event_handler_register(WIFI_EVENT,ESP_EVENT_ANY_ID,wifi_event,NULL);esp_event_handler_register(IP_EVENT,IP_EVENT_STA_GOT_IP,wifi_event,NULL);esp_wifi_set_mode(WIFI_MODE_STA);esp_wifi_set_config(WIFI_IF_STA,&cfg);wifi_started=1;esp_wifi_start();}else{esp_wifi_disconnect();esp_wifi_set_config(WIFI_IF_STA,&cfg);esp_wifi_connect();}ESP_LOGI(TAG,"Connecting to configured Wi-Fi");}
static void command(const uint8_t *p,uint16_t n){if(!n)return;switch(p[0]){case CMD_MENU:case CMD_FISH:case CMD_FIREWORKS:case CMD_HEART:scene_id=SCENE_FISH;break;case CMD_TIMER_START:{uint16_t m=n>2?(uint16_t)(p[1]|p[2]<<8):25;if(m<1)m=1;if(m>120)m=120;timer_remaining=(uint32_t)m*60;timer_state=TIMER_RUNNING;timer_mark_us=esp_timer_get_time();scene_id=SCENE_FISH;break;}case CMD_TIMER_PAUSE:if(timer_state==TIMER_RUNNING){uint32_t e=(esp_timer_get_time()-timer_mark_us)/1000000;timer_remaining=e>=timer_remaining?0:timer_remaining-e;timer_state=TIMER_PAUSED;}else if(timer_state==TIMER_PAUSED){timer_state=TIMER_RUNNING;timer_mark_us=esp_timer_get_time();}break;case CMD_TIMER_RESET:timer_state=TIMER_IDLE;timer_remaining=0;scene_id=SCENE_FISH;break;case CMD_CLAIM_FISH:if(tomatoes){tomatoes--;fish_count++;save();}break;case CMD_FEED:scene_id=SCENE_FISH;feed_x=55+rand()%130;feed_y=28;feed_timer=120;for(int i=0;i<6;i++){flakes[i].x=feed_x+(i-2)*7;flakes[i].y=-i*11;flakes[i].drift=i-3;flakes[i].active=1;}break;case CMD_TAP_GLASS:scene_id=SCENE_FISH;tap_x=120;tap_y=120;tap_timer=28;scatter_timer=26;break;case CMD_COUPLE:scene_id=SCENE_FISH;couple_timer=160;break;case CMD_FRIEND:scene_id=SCENE_FISH;friend_timer=180;break;case CMD_SET_TIME:if(n>=4){clock_seconds=((uint32_t)(p[1]%24)*3600)+((uint32_t)(p[2]%60)*60)+(p[3]%60);clock_mark_us=esp_timer_get_time();clock_valid=1;nvs_handle_t ch;if(nvs_open("cyber",NVS_READWRITE,&ch)==ESP_OK){nvs_set_u32(ch,"clock",clock_seconds);nvs_commit(ch);nvs_close(ch);}}break;case CMD_WIFI_SSID_CHUNK:wifi_chunk(wifi_ssid,sizeof(wifi_ssid),p,n);break;case CMD_WIFI_PASS_CHUNK:wifi_chunk(wifi_pass,sizeof(wifi_pass),p,n);break;case CMD_GRANT_TOMATO:if(n>1){uint32_t sum=tomatoes+p[1];tomatoes=sum>65535?65535:sum;save();}break;case CMD_SYNC_WALLET:if(n>=5){tomatoes=(uint16_t)(p[1]|((uint16_t)p[2]<<8));fish_count=(uint16_t)(p[3]|((uint16_t)p[4]<<8));save();}break;case CMD_SYNC_SPECIES:if(n>=11){for(int i=0;i<10;i++){uint8_t ns=p[i+1]<15?p[i+1]:0xff;if(i<4&&fish_species[i]!=ns){fish_agent_t *a=&fish_agents[i];if(ns<15){int side=(rand()&1)?1:-1;a->x=32+rand()%(W-64);a->y=-a->size;a->vx=0;a->vy=.4f;a->entry_target=48+rand()%130;a->entry_dir=(int8_t)side;a->entry_timer=0;a->heading=1.5708f;a->turn_timer=55;a->speed_timer=30;a->entering=1;entry_splashes[i].x=(int)a->x;entry_splashes[i].y=(int)a->entry_target;entry_splashes[i].dir=side;entry_splashes[i].age=0;entry_splashes[i].active=0;}else a->entering=0;}fish_species[i]=ns;}if(n>=12)seaweed_count=p[11]>4?4:p[11];if(n>=13)bio_flags=p[12]&7;nvs_handle_t sh;if(nvs_open("cyber",NVS_READWRITE,&sh)==ESP_OK){nvs_set_blob(sh,"fishv3",fish_species,sizeof(fish_species));nvs_set_u8(sh,"weeds",seaweed_count);nvs_set_u8(sh,"bio",bio_flags);nvs_commit(sh);nvs_close(sh);}}break;case CMD_CLOCK_VISIBLE:clock_visible=(n>1&&p[1])?1:0;{nvs_handle_t vh;if(nvs_open("cyber",NVS_READWRITE,&vh)==ESP_OK){nvs_set_u8(vh,"clkvis",clock_visible);nvs_commit(vh);nvs_close(vh);}}break;case CMD_WIFI_CONNECT:{nvs_handle_t wh;if(nvs_open("cyber",NVS_READWRITE,&wh)==ESP_OK){nvs_set_str(wh,"ssid",wifi_ssid);nvs_set_str(wh,"pass",wifi_pass);nvs_commit(wh);nvs_close(wh);}if(heap_caps_get_free_size(MALLOC_CAP_INTERNAL)>96*1024)wifi_connect_saved();else ESP_LOGW(TAG,"Wi-Fi skipped to reserve aquarium display memory");break;}default:break;}notify();}
static int cmd_access(uint16_t c,uint16_t ah,struct ble_gatt_access_ctxt *ctx,void *arg){if(ctx->op!=BLE_GATT_ACCESS_OP_WRITE_CHR)return BLE_ATT_ERR_UNLIKELY;uint8_t b[32];uint16_t n=OS_MBUF_PKTLEN(ctx->om);if(n>sizeof(b))return BLE_ATT_ERR_INVALID_ATTR_VALUE_LEN;if(os_mbuf_copydata(ctx->om,0,n,b))return BLE_ATT_ERR_UNLIKELY;command(b,n);return 0;}
static int stat_access(uint16_t c,uint16_t ah,struct ble_gatt_access_ctxt *ctx,void *arg){if(ctx->op!=BLE_GATT_ACCESS_OP_READ_CHR)return BLE_ATT_ERR_UNLIKELY;uint8_t p[10];status_packet(p);return os_mbuf_append(ctx->om,p,10)?BLE_ATT_ERR_INSUFFICIENT_RES:0;}
static const struct ble_gatt_chr_def chr[]={{.uuid=&cmd_uuid.u,.access_cb=cmd_access,.flags=BLE_GATT_CHR_F_WRITE|BLE_GATT_CHR_F_WRITE_NO_RSP},{.uuid=&stat_uuid.u,.access_cb=stat_access,.val_handle=&status_handle,.flags=BLE_GATT_CHR_F_READ|BLE_GATT_CHR_F_NOTIFY},{0}};
static const struct ble_gatt_svc_def svc[]={{.type=BLE_GATT_SVC_TYPE_PRIMARY,.uuid=&svc_uuid.u,.characteristics=chr},{0}};
static int gap(struct ble_gap_event *e,void *arg);
static void adv(void){struct ble_hs_adv_fields f={0};const char name[]="CyberFish";f.flags=BLE_HS_ADV_F_DISC_GEN|BLE_HS_ADV_F_BREDR_UNSUP;f.name=(const uint8_t*)name;f.name_len=sizeof(name)-1;f.name_is_complete=1;ble_gap_adv_set_fields(&f);struct ble_gap_adv_params a={0};a.conn_mode=BLE_GAP_CONN_MODE_UND;a.disc_mode=BLE_GAP_DISC_MODE_GEN;ble_gap_adv_start(own_addr_type,NULL,BLE_HS_FOREVER,&a,gap,NULL);}
static int gap(struct ble_gap_event *e,void *arg){if(e->type==BLE_GAP_EVENT_CONNECT){if(!e->connect.status){ble_conn=e->connect.conn_handle;scene_id=SCENE_FISH;notify();}else adv();}else if(e->type==BLE_GAP_EVENT_DISCONNECT){ble_conn=BLE_HS_CONN_HANDLE_NONE;adv();}else if(e->type==BLE_GAP_EVENT_ADV_COMPLETE)adv();else if(e->type==BLE_GAP_EVENT_SUBSCRIBE)notify();return 0;}
static void sync_cb(void){ble_hs_id_infer_auto(0,&own_addr_type);adv();}
static void host_task(void *arg){nimble_port_run();nimble_port_freertos_deinit();}
static void ble_init(void){nimble_port_init();ble_svc_gap_init();ble_svc_gatt_init();ble_svc_gap_device_name_set("CyberFish");ble_hs_cfg.sync_cb=sync_cb;ble_gatts_count_cfg(svc);ble_gatts_add_svcs(svc);nimble_port_freertos_init(host_task);}
void app_main(void){
    srand((unsigned)esp_timer_get_time());
    esp_err_t ne=nvs_flash_init();
    if(ne==ESP_ERR_NVS_NO_FREE_PAGES||ne==ESP_ERR_NVS_NEW_VERSION_FOUND){ESP_ERROR_CHECK(nvs_flash_erase());ESP_ERROR_CHECK(nvs_flash_init());}
    nvs_handle_t h;
    if(nvs_open("cyber",NVS_READONLY,&h)==ESP_OK){
        nvs_get_u16(h,"tomato",&tomatoes);nvs_get_u16(h,"fish",&fish_count);
        nvs_get_u32(h,"clock",&clock_seconds);nvs_get_u8(h,"clkvis",&clock_visible);nvs_get_u8(h,"weeds",&seaweed_count);nvs_get_u8(h,"bio",&bio_flags);size_t species_len=sizeof(fish_species);nvs_get_blob(h,"fishv3",fish_species,&species_len);
        size_t sl=sizeof(wifi_ssid),pl=sizeof(wifi_pass);nvs_get_str(h,"ssid",wifi_ssid,&sl);nvs_get_str(h,"pass",wifi_pass,&pl);
        nvs_close(h);if(clock_seconds<86400){clock_valid=1;clock_mark_us=esp_timer_get_time();}
    }
    gpio_config_t bl={.pin_bit_mask=1ULL<<PIN_TFT_BL,.mode=GPIO_MODE_OUTPUT};ESP_ERROR_CHECK(gpio_config(&bl));
    spi_bus_config_t bus={.sclk_io_num=PIN_SCLK,.mosi_io_num=PIN_MOSI,.miso_io_num=-1,.quadwp_io_num=-1,.quadhd_io_num=-1,.max_transfer_sz=W*H*2};
    ESP_ERROR_CHECK(spi_bus_initialize(SPI2_HOST,&bus,SPI_DMA_CH_AUTO));
    lcd_dma_done=xSemaphoreCreateBinary();if(!lcd_dma_done){ESP_LOGE(TAG,"LCD DMA completion semaphore allocation failed");return;}
    esp_lcd_panel_io_spi_config_t io={.dc_gpio_num=PIN_TFT_DC,.cs_gpio_num=PIN_TFT_CS,.pclk_hz=20000000,.lcd_cmd_bits=8,.lcd_param_bits=8,.spi_mode=0,.trans_queue_depth=1,.on_color_trans_done=lcd_color_trans_done};
    ESP_ERROR_CHECK(esp_lcd_new_panel_io_spi((esp_lcd_spi_bus_handle_t)SPI2_HOST,&io,&panel_io));
    esp_lcd_panel_dev_config_t dev={.reset_gpio_num=PIN_TFT_RST,.rgb_ele_order=LCD_RGB_ELEMENT_ORDER_RGB,.bits_per_pixel=16};
    ESP_ERROR_CHECK(esp_lcd_new_panel_st7789(panel_io,&dev,&panel));ESP_ERROR_CHECK(esp_lcd_panel_reset(panel));
    ESP_ERROR_CHECK(esp_lcd_panel_init(panel));ESP_ERROR_CHECK(esp_lcd_panel_invert_color(panel,true));
    ESP_ERROR_CHECK(esp_lcd_panel_mirror(panel,true,false));ESP_ERROR_CHECK(esp_lcd_panel_disp_on_off(panel,true));
    // RGB332 scene buffer is 57.6 KB; the DMA staging strip is 7.5 KB.
    // This keeps 240x240 detail while fitting C3's fragmented internal RAM.
    fb=heap_caps_malloc(FB_W*FB_H,MALLOC_CAP_INTERNAL|MALLOC_CAP_8BIT);
    linebuf=heap_caps_malloc(W*16*sizeof(uint16_t),MALLOC_CAP_INTERNAL|MALLOC_CAP_DMA|MALLOC_CAP_8BIT);
    if(!fb||!linebuf){ESP_LOGE(TAG,"Display memory allocation failed; free=%u largest=%u",(unsigned)heap_caps_get_free_size(MALLOC_CAP_INTERNAL),(unsigned)heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL));return;}
    for(int i=0;i<256;i++){uint8_t r=(i>>5)&7,g=(i>>2)&7,b=i&3;rgb332_to_565[i]=(uint16_t)(((r*31/7)<<11)|((g*63/7)<<5)|(b*31/3));}
    ESP_LOGI(TAG,"240x240 aquarium buffer ready: RGB332=%u bytes, DMA strip=%u bytes, free=%u",(unsigned)(FB_W*FB_H),(unsigned)(W*16*sizeof(uint16_t)),(unsigned)heap_caps_get_free_size(MALLOC_CAP_INTERNAL));
    gpio_set_level(PIN_TFT_BL,1);
    ble_init();
    // Wi-Fi is deferred until the aquarium is already running, preserving the display first.
    ESP_LOGI(TAG,"Aquarium renderer ready: direct 240x240 ST7789, BLE CyberFish");
    int64_t last_frame_us=esp_timer_get_time();TickType_t frame_wake=xTaskGetTickCount();
    const TickType_t frame_period=pdMS_TO_TICKS(50);
    int64_t diag_start_us=esp_timer_get_time(),diag_render_us=0,diag_tx_us=0;int diag_frames=0;
    while(1){
        int64_t now=esp_timer_get_time();float dt=(float)(now-last_frame_us)/50000.0f;last_frame_us=now;
        if(dt<0.1f)dt=0.1f;
        if(dt>2.0f)dt=2.0f;
        anim_frame+=dt;frame_no=(int)anim_frame;
        if(timer_state==TIMER_RUNNING){uint32_t e=(now-timer_mark_us)/1000000;if(e){timer_mark_us+=(int64_t)e*1000000;if(e>=timer_remaining){timer_remaining=0;timer_state=TIMER_DONE;tomatoes++;save();}else timer_remaining-=e;notify();}}
        if(clock_valid){uint32_t ce=(uint32_t)((now-clock_mark_us)/1000000);if(ce){clock_seconds=(clock_seconds+ce)%86400;clock_mark_us+=(int64_t)ce*1000000;}}
        int64_t render_begin_us=esp_timer_get_time();
        aquarium_step(dt);scene_id=SCENE_FISH;render();render_interactions();render_clock();
        diag_render_us+=esp_timer_get_time()-render_begin_us;
        int64_t tx_begin_us=esp_timer_get_time();
        for(int y=0;y<H;y+=16){
            int rows=(H-y)<16?(H-y):16;
            for(int row=0;row<rows;row++)for(int x=0;x<W;x++){
                uint16_t rgb=rgb332_to_565[fb[(y+row)*FB_W+x]];
                linebuf[row*W+x]=(uint16_t)((rgb>>8)|(rgb<<8));
            }
            esp_err_t draw=esp_lcd_panel_draw_bitmap(panel,0,y,W,y+rows,linebuf);
            if(draw!=ESP_OK)ESP_LOGW(TAG,"Display strip refresh failed at y=%d: %s",y,esp_err_to_name(draw));
            else if(xSemaphoreTake(lcd_dma_done,portMAX_DELAY)!=pdTRUE)ESP_LOGE(TAG,"LCD DMA completion wait failed at y=%d",y);
        }
        diag_tx_us+=esp_timer_get_time()-tx_begin_us;diag_frames++;
        int64_t diag_now=esp_timer_get_time();if(diag_now-diag_start_us>=1000000){ESP_LOGI(TAG,"render fps=%d avg render=%lldms transfer=%lldms heap=%u",diag_frames,(long long)(diag_render_us/diag_frames/1000),(long long)(diag_tx_us/diag_frames/1000),(unsigned)heap_caps_get_free_size(MALLOC_CAP_INTERNAL));diag_frames=0;diag_render_us=0;diag_tx_us=0;diag_start_us=diag_now;}
        vTaskDelayUntil(&frame_wake,frame_period);
    }
}
