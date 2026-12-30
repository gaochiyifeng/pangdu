package cn.pocket.assistant.pc

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Look only for the requested published service. No TCP connection while discovering. */
@Suppress("DEPRECATION")
internal suspend fun discoverByCode(context:Context,code:String):DeviceCode.Candidate? {
    require(DeviceCode.digits(code)!=null)
    val nsd=context.getSystemService(NsdManager::class.java)?:return null
    val manager=context.getSystemService(ConnectivityManager::class.java)?:return null
    val network=manager.activeNetwork?:return null
    val capabilities=manager.getNetworkCapabilities(network)?:return null
    if(!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
        !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))return null
    val first=AtomicReference<String?>(null)
    val rejected=AtomicBoolean(false)
    val closed=AtomicBoolean(false)
    val resolving=AtomicBoolean(false)
    val resolved=CompletableDeferred<NsdServiceInfo?>()
    fun reject(){
        rejected.set(true)
        resolved.complete(null)
    }
    val resolution=object:NsdManager.ResolveListener {
        override fun onResolveFailed(info:NsdServiceInfo,error:Int){resolving.set(false);reject()}
        override fun onServiceResolved(info:NsdServiceInfo) {
            resolving.set(false)
            if(info.serviceName!=first.get() || !DeviceCode.matches(code,info.serviceType,info.serviceName))reject()
            else resolved.complete(info)
        }
    }
    val discovery=object:NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(type:String){
            if(closed.get())runCatching{nsd.stopServiceDiscovery(this)}
        }
        override fun onStartDiscoveryFailed(type:String,error:Int)=reject()
        override fun onStopDiscoveryFailed(type:String,error:Int)=reject()
        override fun onDiscoveryStopped(type:String){if(!closed.get())reject()}
        override fun onServiceLost(info:NsdServiceInfo){
            if(DeviceCode.matches(code,info.serviceType,info.serviceName))reject()
        }
        override fun onServiceFound(info:NsdServiceInfo){
            if(closed.get()||rejected.get()||!DeviceCode.matches(code,info.serviceType,info.serviceName))return
            if(!first.compareAndSet(null,info.serviceName)){reject();return}
            resolving.set(true)
            if(!closed.get())runCatching{nsd.resolveService(info,resolution)}.onFailure{reject()}
        }
    }
    try {
        nsd.discoverServices(LanDiscovery.TYPE,NsdManager.PROTOCOL_DNS_SD,discovery)
        val match=withTimeoutOrNull(5000){resolved.await()}?:return null
        // Keep listening for a second matching publication before offering the user a candidate.
        delay(2200)
        if(rejected.get() || manager.activeNetwork!=network)return null
        if(Build.VERSION.SDK_INT>=33 && match.network?.let{it!=network}==true)return null
        val links=manager.getLinkProperties(network)?.linkAddresses?.map{it.address to it.prefixLength}?:return null
        val addresses=if(Build.VERSION.SDK_INT>=34)match.hostAddresses else listOfNotNull(match.host)
        return DeviceCode.candidate(code,match.serviceType,match.serviceName,match.port,addresses,links)
    } finally {
        closed.set(true)
        runCatching{nsd.stopServiceDiscovery(discovery)}
        if(Build.VERSION.SDK_INT>=34 && resolving.get())runCatching{nsd.stopServiceResolution(resolution)}
    }
}
