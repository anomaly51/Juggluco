/*      This file is part of Juggluco, an Android app to receive and display         */
/*      glucose values from Freestyle Libre 2 and 3 sensors.                         */
/*                                                                                   */
/*      Copyright (C) 2021 Jaap Korthals Altes <jaapkorthalsaltes@gmail.com>         */
/*                                                                                   */
/*      Juggluco is free software: you can redistribute it and/or modify             */
/*      it under the terms of the GNU General Public License as published            */
/*      by the Free Software Foundation, either version 3 of the License, or         */
/*      (at your option) any later version.                                          */
/*                                                                                   */
/*      Juggluco is distributed in the hope that it will be useful, but              */
/*      WITHOUT ANY WARRANTY; without even the implied warranty of                   */
/*      MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.                         */
/*      See the GNU General Public License for more details.                         */
/*                                                                                   */
/*      You should have received a copy of the GNU General Public License            */
/*      along with Juggluco. If not, see <https://www.gnu.org/licenses/>.            */
/*                                                                                   */
/*      Fri Jan 27 15:22:27 CET 2023                                                 */


#include <algorithm>
#include <vector>
#include <stdio.h>
#include <jni.h>
#include "SensorGlucoseData.hpp"
#include "sensoren.hpp"
#include "settings/settings.hpp"
#include "share/fromjava.h"
#include "datbackup.hpp"
#include "gluconfig.hpp"

#define LOGGERTAG(...) LOGGER("watchvalue: " __VA_ARGS__)
#define LOGSTRINGTAG(...) LOGSTRING("watchvalue: " __VA_ARGS__)
extern Sensoren *sensors;
extern std::vector<int> usedsensors;
const int maxwatchage=maxbluetoothage;
extern bool networkpresent;

#define javapackage "tk/glucodata/"

extern void resetnetwork();
static void keepnet(uint32_t wastime,uint32_t nu,int minutes) {
    const bool fromother=backup&&networkpresent&&settings->data()->nobluetooth ;
    if(fromother) {
        const uint32_t age=nu-wastime;
        const int requestage=minutes*108;
        if(age>requestage) {
            static uint32_t nextwake=0;
            if(nu>nextwake) {
                static bool wakenext=false;
                if(!wakenext) {
                    resetnetwork();
                    wakenext=true;
                    }
                else  {
                    backup->getupdatedata()->wakestreamsender();
                    nextwake=nu+60u;
                    wakenext=false;
                    }
                }
            }
        }
    }

extern std::pair<const SensorGlucoseData *,int> getlaststream(const uint32_t nu) ;
std::pair<const SensorGlucoseData *,int> getlaststream(const uint32_t nu) {
//     uint32_t mintime=nu-maxwatchage;
   uint32_t mintime=0;
   const SensorGlucoseData *take=nullptr;
   int pos=-1;
   const int total=usedsensors.size();
   // While two sensors are worn, follow the newest that is still reporting.
   // Same rule as UploadReadings.java and CurrentSensor.java.
   constexpr uint32_t ownership=15U*60U;
   int takenindex=-1;
   int  minutes=15;

    for(int i=0;i<total ;i++) {
        const int index=usedsensors[i];
        const SensorGlucoseData *hist=sensors->getSensorData(index);
        const int hiermin=hist->getminstreaminterval();
        if(hiermin<minutes)
            minutes=hiermin;
        const ScanData *poll=hist->lastValidStream();
        if(poll) {
            const uint32_t then=poll->t;
            const bool newer=index>takenindex;
            if(!take||(newer?then+ownership>=mintime:then>mintime+ownership)) {
                mintime=then;
                take=hist;
                pos=i;
                takenindex=index;
                }
            }
        }
    keepnet(mintime,nu,minutes);
   if(total>1)
      ++pos;
    LOGAR("end getlaststream");
    return {take,pos};
    }

extern "C" JNIEXPORT jlong  JNICALL   fromjava(lastglucosetime)(JNIEnv *env, jclass cl) {
    const auto [hist,index]=getlaststream(maxwatchage);
    if(hist) 
        return hist->lastValidStream()->t*1000LL;
        
    return 0LL;
       }

extern "C" JNIEXPORT jlongArray JNICALL
fromjava(recentCurrentSensorReadingTimes)(JNIEnv *env,jclass cl,
                                          jint requestedLimit) {
    constexpr int maximumLimit=256;
    const int limit=std::clamp<int>(requestedLimit,0,maximumLimit);
    if(limit==0||!sensors)
        return env->NewLongArray(0);

    // Keep this selection identical to lastglucose(): during a handover only
    // the polls belonging to the sensor with the newest valid stream value
    // contribute to the cadence shown for that current reading.
    const auto [hist,index]=getlaststream(maxwatchage);
    if(!hist)
        return env->NewLongArray(0);

    const auto polls=hist->getPolldata();
    if(polls.empty())
        return env->NewLongArray(0);

    const auto now=time(nullptr);
    const uint32_t latestActual=now>0&&
            static_cast<uint64_t>(now)<static_cast<uint64_t>(UINT32_MAX)-60ULL
            ?static_cast<uint32_t>(now)+60U:UINT32_MAX;
    std::vector<jlong> timestamps;
    timestamps.reserve(std::min(polls.size(),static_cast<size_t>(limit)));
    for(const ScanData &poll:polls) {
        if(!poll.t||poll.t>latestActual||!poll.valid(0))
            continue;
        timestamps.push_back(static_cast<jlong>(poll.t)*1000LL);
        }
    std::sort(timestamps.begin(),timestamps.end());
    timestamps.erase(std::unique(timestamps.begin(),timestamps.end()),
                     timestamps.end());
    if(timestamps.size()>static_cast<size_t>(limit))
        timestamps.erase(timestamps.begin(),
                         timestamps.begin()+timestamps.size()-limit);

    jlongArray result=env->NewLongArray(static_cast<jsize>(timestamps.size()));
    if(result&&!timestamps.empty())
        env->SetLongArrayRegion(result,0,
                static_cast<jsize>(timestamps.size()),timestamps.data());
    return result;
    }






int getglucosestr(double nonconvert,char *glucosestr,int maxglucosestr,int glucoselowest,int glucosehighest) ;

#include "calibrate/Calibrator.hpp"

/** Whether the user really calibrated the current sensor. */
bool currentSensorCalibrated() {
    const auto [hist,_]=getlaststream(time(nullptr));
    if(!hist)
        return false;
    const ScanData *poll=hist->lastValidStream();
    if(!poll)
        return false;
    auto calibrate= make_calibrator<ScanData>(hist);
    return !isnan(calibrate.calibrateNowNoCheck(*poll));
    }
extern float threshold(float drate);
extern "C" JNIEXPORT jobject  JNICALL   fromjava(lastglucose)(JNIEnv *env, jclass cl) {
//    const uint32_t nu=time(nullptr);
    const auto [hist,index]=getlaststream(maxwatchage);
    if(!hist)  {
        LOGSTRINGTAG("getlaststream(maxwatchage)=null\n");
        return nullptr;
        }
    const ScanData *poll=hist->lastValidStream();
    if(!poll) {
        return nullptr;
        }

    if(!poll->valid())  {
        LOGSTRINGTAG("glucose = 0\n");
        return nullptr;
        }
    double nonconvert;
    auto calibrate= make_calibrator<ScanData>(hist);
    if(double cali=calibrate.calibrateNow(*poll);!isnan(cali)) {
        nonconvert=cali;
        }
     else {
        nonconvert=poll->getmgdL();
        }
    const int maxbuf=20;
    char buf[maxbuf];
    getglucosestr(nonconvert,buf,maxbuf,hist->getminmgdL(), hist->getmaxmgdL());
    static constexpr const char glucoseclass[]= javapackage "strGlucose";
    static  jclass  item=  (jclass) env->NewGlobalRef(env->FindClass(glucoseclass));
    if(!item) {
        LOGGERTAG("FindClass(%s) failed\n",glucoseclass);
        return nullptr;
        }
    static constexpr const char glsig[]= "(JLjava/lang/String;Ljava/lang/String;FII)V";
    static jmethodID iconstruct = env->GetMethodID(item,"<init>",glsig);
    if(!iconstruct) {
        LOGGERTAG("GetMethodID(item,<init>,%s) failed\n", glsig);
        return nullptr;
        }
    const jlong tim=poll->gettime();
    const char *sensorid=hist->othershortsensorname().data();
    const int sensorgen2=hist->getSensorgen2();
 
    LOGGERTAG("strGlucose(%lld,%s,%s,%.1f,%d,%d)\n",(long long)tim,buf,sensorid,poll->ch,index,sensorgen2);
    const float rateofchange=( nonconvert<hist->getminmgdL()||nonconvert>hist->getmaxmgdL())?NAN:threshold(poll->ch);
    return env->NewObject(item,iconstruct,tim,env->NewStringUTF(buf),env->NewStringUTF(sensorid),rateofchange,index,sensorgen2);
       }



#include <jni.h>
#include <android/log.h>

///#define fromjava(x) Java_com_example_android_wearable_datalayer_Natives_ ##x
    /*
struct glucose  {
    uint32_t time;
    float value;
    float rate;
    };
const char LOG_ID[]="Natives";
const int pri=3;

#define LOGGERTAG(...) __android_log_print(pri,LOG_ID,__VA_ARGS__)
*/

/*
static  jclass  jglucoseclass;
extern "C" JNIEXPORT jobject  JNICALL   fromjava(bytearray2glucose)(JNIEnv *env, jclass cl,jbyteArray jar) {
    jsize lens=env->GetArrayLength(jar);
    jbyte data[lens];
    env->GetByteArrayRegion(jar, 0, lens,data);
    const glucose *gl=reinterpret_cast<const glucose*>(data);
    const char sig[]= "(JFF)V";
    static jmethodID iconstruct = env->GetMethodID(jglucoseclass,"<init>",sig);
    if(!iconstruct) {
        LOGGERTAG("GetMethodID(jglucoseclass,<init>,%s) failed\n",sig);
        return nullptr;
        }
    return env->NewObject(jglucoseclass,iconstruct,(jlong)gl->time,gl->value,gl->rate);
    }
bool loadglucoseclass(JNIEnv *env) {
    const char glucosestr[]= javapackage "Glucose";
    jglucoseclass=  (jclass) env->NewGlobalRef(env->FindClass(glucosestr));
    if(!jglucoseclass) {
        LOGGERTAG(R"(FindClass()" "%s" R"() failed)" "\n",glucosestr);
        return false;
        }
    return true;
}
extern "C" JNIEXPORT jbyteArray JNICALL   fromjava(glucose2bytearray)(JNIEnv *env, jclass cl,jobject jglucose) {
    static jfieldID jtime=env->GetFieldID(jglucoseclass,"time","J");
    jlong time=env->GetLongField(jglucose,jtime);
    static jfieldID jvalue=env->GetFieldID(jglucoseclass,"value","F");
    jfloat value=env->GetFloatField(jglucose,jvalue);
    static jfieldID jrate=env->GetFieldID(jglucoseclass,"rate","F");
    jfloat rate=env->GetFloatField(jglucose,jrate);
    glucose gl{(uint32_t)time,value,rate};
    constexpr const int len=sizeof(gl);
    jbyteArray uit = env->NewByteArray(len);
    env->SetByteArrayRegion(uit, 0, len, reinterpret_cast<const jbyte *>(&gl));
    return uit;
    }
*/
//    jbyteArray uit = envin->NewByteArray(uitlen);
 //   envin->SetByteArrayRegion(uit, 0, uitlen, key->data());



