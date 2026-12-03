package com.example.carwithin;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.*;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.net.*;
import android.net.wifi.WifiManager;
import android.net.wifi.WpsInfo;
import android.net.wifi.p2p.*;
import android.os.*;
import java.net.*;
import java.util.*;

/** All manager callbacks and state live on the main thread. Never expose a route before owner validation. */
@SuppressLint("MissingPermission")
public final class P2pController {
    public static final long BUSY_RETRY_DELAY_MS = 500L;
    public record Route(Target target, String iface, Inet4Address local, Inet4Address remote, Network network) {}
    public interface Listener {
        void log(String message);
        void peers(List<WifiP2pDevice> peers);
        void route(Route route);
        void connectionStatus(String message, boolean connecting);
    }
    private final Context context;
    private final Listener listener;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final WifiP2pManager manager;
    private WifiP2pManager.Channel channel;
    private Target target;
    private Route route;
    private int generation, verification, scanSequence;
    private boolean closed, connecting, awaitingGroup;
    private final BroadcastReceiver receiver=new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String a=i.getAction();
            if(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION.equals(a)) {
                boolean enabled=i.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE,-1)==WifiP2pManager.WIFI_P2P_STATE_ENABLED;
                if(enabled) {
                    listener.log("P2P 系统状态：可用");
                } else {
                    String hint=formatSwitchHint(isWifiEnabled(),isLocationEnabled());
                    String msg=hint.isEmpty()?"P2P 系统状态：未启用":"P2P 系统状态：未启用（"+hint+"）";
                    listener.log(msg);
                    fail(msg);
                }
            } else if(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION.equals(a))refreshPeers();
            else if(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(a)) {
                NetworkInfo info=i.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO);
                if(info!=null && !info.isConnected()) {
                    if(route!=null)fail("P2P 链路已断开");
                }
                else verify(generation);
            }
        }
    };
    public P2pController(Context context,Listener listener) {
        this.context=context;this.listener=listener;
        manager=(WifiP2pManager)context.getSystemService(Context.WIFI_P2P_SERVICE);
        if(manager!=null)channel=manager.initialize(context,Looper.getMainLooper(),()->{
            channel=null;fail("P2P 系统通道已关闭，请重新打开 App");
        });
        IntentFilter f=new IntentFilter();
        f.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION);
        f.addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION);
        f.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        if(Build.VERSION.SDK_INT>=33)context.registerReceiver(receiver,f,Context.RECEIVER_NOT_EXPORTED);
        else context.registerReceiver(receiver,f);
    }

    public static String describeFailureReason(int reason) {
        return switch (reason) {
            case WifiP2pManager.ERROR -> "reason=0(ERROR 系统内部错误)";
            case WifiP2pManager.P2P_UNSUPPORTED -> "reason=1(P2P_UNSUPPORTED 不支持直连)";
            case WifiP2pManager.BUSY -> "reason=2(BUSY 通道正忙)";
            case WifiP2pManager.NO_SERVICE_REQUESTS -> "reason=3(NO_SERVICE_REQUESTS 无服务请求)";
            default -> "reason=" + reason + "(UNKNOWN 未知错误)";
        };
    }

    public static String formatSwitchHint(boolean wifiEnabled, boolean locationEnabled) {
        if (!wifiEnabled && !locationEnabled) {
            return "检测到系统 Wi-Fi 与全局定位服务均未开启";
        }
        if (!wifiEnabled) {
            return "检测到系统 Wi-Fi 开关未开启";
        }
        if (!locationEnabled) {
            return "检测到系统全局定位服务（位置信息）未开启";
        }
        return "";
    }

    public static String formatPreflightLog(
            boolean wifiEnabled,
            boolean locationEnabled,
            boolean hasNearbyWifi,
            boolean hasFineLocation,
            int sdkInt) {
        String switchHint = formatSwitchHint(wifiEnabled, locationEnabled);
        List<String> issues = new ArrayList<>();
        if (!switchHint.isEmpty()) {
            issues.add(switchHint);
        }
        if (!hasNearbyWifi) {
            issues.add("未授予 NEARBY_WIFI_DEVICES 权限");
        }
        if (!hasFineLocation) {
            issues.add("未授予 ACCESS_FINE_LOCATION 精确位置权限");
        }
        StringBuilder sb = new StringBuilder();
        if (!issues.isEmpty()) {
            sb.append("✗ P2P 扫描前置检查异常：").append(String.join("；", issues)).append("（");
        } else {
            sb.append("P2P 扫描前置检查通过（");
        }
        sb.append("Wi-Fi=").append(wifiEnabled ? "开" : "关")
                .append("，定位服务=").append(locationEnabled ? "开" : "关")
                .append("，NEARBY=").append(hasNearbyWifi ? "已授" : "缺失")
                .append("，FINE_LOC=").append(hasFineLocation ? "已授" : "缺失")
                .append("，API=").append(sdkInt).append("）");
        return sb.toString();
    }

    public static String formatFailureMessage(
            String operation,
            int reason,
            boolean wifiEnabled,
            boolean locationEnabled) {
        String base = operation + "失败：" + describeFailureReason(reason);
        String hint = formatSwitchHint(wifiEnabled, locationEnabled);
        return hint.isEmpty() ? base : base + "（" + hint + "）";
    }

    private boolean isWifiEnabled() {
        WifiManager wifi = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        return wifi != null && wifi.isWifiEnabled();
    }

    private boolean isLocationEnabled() {
        LocationManager lm = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return false;
        if (Build.VERSION.SDK_INT >= 28) {
            return lm.isLocationEnabled();
        }
        return lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
                || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
    }

    private boolean ready() {
        if(closed||manager==null||channel==null){
            listener.log("此设备的 P2P 服务不可用（manager="+(manager!=null)+", channel="+(channel!=null)+"）");
            return false;
        }
        boolean hasNearby=Build.VERSION.SDK_INT<33||
                context.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES)==PackageManager.PERMISSION_GRANTED;
        boolean hasFine=context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)==PackageManager.PERMISSION_GRANTED;
        if(!hasNearby){
            listener.log("P2P 权限缺失：未授予附近 Wi-Fi 设备权限 (NEARBY_WIFI_DEVICES)");
            return false;
        }
        if(Build.VERSION.SDK_INT<33 && !hasFine){
            listener.log("P2P 权限缺失：未授予精确位置权限 (ACCESS_FINE_LOCATION)");
            return false;
        }
        return true;
    }

    public void scan() {
        if(connecting || !ready())return;
        int seq=++scanSequence;
        boolean wifiEnabled=isWifiEnabled();
        boolean locationEnabled=isLocationEnabled();
        boolean hasNearby=Build.VERSION.SDK_INT<33||
                context.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES)==PackageManager.PERMISSION_GRANTED;
        boolean hasFine=context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)==PackageManager.PERMISSION_GRANTED;
        listener.log(formatPreflightLog(wifiEnabled,locationEnabled,hasNearby,hasFine,Build.VERSION.SDK_INT));
        if(route==null)listener.connectionStatus("正在扫描 P2P 设备…",false);
        runDiscoverPeers(seq,true);
    }

    private void runDiscoverPeers(int seq, boolean allowBusyRetry) {
        if(closed || connecting || scanSequence!=seq || !ready())return;
        manager.discoverPeers(channel,new WifiP2pManager.ActionListener() {
            @Override public void onSuccess(){
                if(closed || scanSequence!=seq)return;
                if(!allowBusyRetry)listener.log("BUSY 清理后重试 discoverPeers 成功");
                refreshPeers();
            }
            @Override public void onFailure(int reason){
                if(closed || scanSequence!=seq)return;
                if(reason==WifiP2pManager.BUSY && allowBusyRetry) {
                    listener.log("discoverPeers 首次失败："+describeFailureReason(reason)
                            +"，正在调用 cancelConnect / removeGroup 清理残留 P2P 会话，500ms 后自动重试…");
                    if(!connecting && route==null) {
                        listener.connectionStatus("P2P 通道正忙（"+describeFailureReason(reason)+"），正在清理并重试…",false);
                    }
                    resetBusyP2pSessionAndRetry(seq);
                    return;
                }
                String op=allowBusyRetry?"discoverPeers 扫描":"discoverPeers 重试扫描";
                String message=formatFailureMessage(op,reason,isWifiEnabled(),isLocationEnabled());
                listener.log("✗ "+message);
                if(!connecting && route==null)listener.connectionStatus(message,false);
            }
        });
    }

    private void resetBusyP2pSessionAndRetry(int seq) {
        if(closed || scanSequence!=seq || !ready())return;
        manager.cancelConnect(channel,logAction("BUSY清理 cancelConnect"));
        manager.removeGroup(channel,logAction("BUSY清理 removeGroup"));
        main.postDelayed(()->{
            if(closed || connecting || scanSequence!=seq || !ready())return;
            listener.log("500ms 延迟结束，开始自动重试 discoverPeers…");
            runDiscoverPeers(seq,false);
        },BUSY_RETRY_DELAY_MS);
    }

    private WifiP2pManager.ActionListener logAction(String name) {
        return new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() {
                if(!closed)listener.log(name+" 成功");
            }
            @Override public void onFailure(int reason) {
                if(!closed)listener.log(name+" 返回："+describeFailureReason(reason));
            }
        };
    }

    private void refreshPeers() {
        if(ready())manager.requestPeers(channel,list->{
            if(closed)return;
            listener.peers(new ArrayList<>(list.getDeviceList()));
            if(!connecting && route==null)listener.connectionStatus(
                    list.getDeviceList().isEmpty()?"正在查找设备，请确认仪表已开启投屏":"请选择要连接的仪表",false);
        });
    }

    public void connect(Target wanted, boolean automatic) {
        if(!ready() || connecting)return;
        if(route!=null && route.target().equals(wanted))return;
        scanSequence++;
        int gen=++generation;
        target=wanted;
        invalidate();
        connecting=true;
        awaitingGroup=false;
        updateStatus(automatic?"正在尝试重连上次的仪表…":"正在查找所选仪表…");
        manager.requestGroupInfo(channel,group->{
            if(!current(gen))return;
            if(group==null) {
                findTarget(gen, SystemClock.elapsedRealtime()+10000, true);
            } else if(matchesGroup(group)) {
                awaitingGroup=true;
                verify(gen);
            } else if(automatic) {
                fail("已有其他 P2P 连接，请手动扫描并选择仪表");
            } else {
                manager.removeGroup(channel,action("清理旧组 removeGroup",()->findTarget(
                        gen, SystemClock.elapsedRealtime()+10000, true),gen));
            }
        });
        main.postDelayed(()->{
            if(!current(gen) || !connecting)return;
            fail("P2P 连接超时，请检查仪表投屏模式后重试");
            if(ready())manager.cancelConnect(channel,logAction("超时取消 cancelConnect"));
        },30000);
    }

    private void findTarget(int gen, long deadline, boolean startDiscovery) {
        if(!current(gen))return;
        manager.requestPeers(channel,list->{
            if(!current(gen))return;
            for(WifiP2pDevice peer:list.getDeviceList()) {
                if(target.matches(peer.deviceName,peer.deviceAddress)) {
                    startConnect(gen,peer.deviceAddress);
                    return;
                }
            }
            if(SystemClock.elapsedRealtime()>=deadline) {
                fail("未找到所选仪表，请开启仪表投屏后重试");
                return;
            }
            if(startDiscovery)manager.discoverPeers(channel,action("扫描仪表 discoverPeers",()->{},gen));
            main.postDelayed(()->findTarget(gen,deadline,false),800);
        });
    }

    private void startConnect(int gen, String address) {
        WifiP2pConfig config=new WifiP2pConfig();
        config.deviceAddress=address;
        config.wps.setup=WpsInfo.PBC;
        config.groupOwnerIntent=0;
        updateStatus("正在连接 "+target.name()+"，请留意系统提示");
        manager.connect(channel,config,action("连接请求 connect",()->{
            awaitingGroup=true;
            verify(gen);
        },gen));
    }

    private boolean matchesGroup(WifiP2pGroup group) {
        WifiP2pDevice owner=group.getOwner();
        return !group.isGroupOwner() && owner!=null &&
                target.matchesOwner(owner.deviceName,group.getNetworkName(),owner.deviceAddress);
    }

    private void updateStatus(String message) {
        listener.connectionStatus(message,connecting);
        listener.log(message);
    }

    private void fail(String message) {
        generation++;
        target=null;
        connecting=false;
        awaitingGroup=false;
        invalidate();
        updateStatus(message);
    }

    private boolean current(int gen){return !closed&&generation==gen;}
    private void verify(int gen) {
        if(!awaitingGroup || target==null || !ready())return;
        int check=++verification;
        manager.requestConnectionInfo(channel,info->{
            if(!current(gen)||verification!=check)return;
            if(!info.groupFormed) {
                if(route!=null)fail("P2P 链路已断开");
                else retryVerification(gen,check);
                return;
            }
            manager.requestGroupInfo(channel,group->{
                if(!current(gen)||verification!=check)return;
                if(group==null) {
                    retryVerification(gen,check);
                    return;
                }
                if(info.isGroupOwner||!matchesGroup(group)) {
                    fail("P2P 组主身份与所选仪表不符，连接未通过核对");
                    return;
                }
                try {
                    if(!(info.groupOwnerAddress instanceof Inet4Address))throw new IllegalStateException("未获得仪表 IPv4");
                    String iface=group.getInterface();NetworkInterface ni=NetworkInterface.getByName(iface);
                    if(ni==null)throw new IllegalStateException("P2P 接口尚未就绪");
                    Inet4Address local=null;
                    for(InetAddress ip:Collections.list(ni.getInetAddresses()))if(ip instanceof Inet4Address&&!ip.isLoopbackAddress())local=(Inet4Address)ip;
                    if(local==null) {retryVerification(gen,check);return;}
                    ConnectivityManager cm=(ConnectivityManager)context.getSystemService(Context.CONNECTIVITY_SERVICE);
                    Network network=null;
                    for(Network n:cm.getAllNetworks()) {
                        LinkProperties lp=cm.getLinkProperties(n);
                        if(lp!=null && iface.equals(lp.getInterfaceName()))network=n;
                    }
                    Route next=new Route(target,iface,local,(Inet4Address)info.groupOwnerAddress,network);
                    connecting=false;
                    if(route!=null && route.equals(next))return;
                    if(route!=null)invalidate();route=next;
                    listener.log("身份已核对："+target.mac()+"，"+iface+" "+local.getHostAddress()+" → "+next.remote().getHostAddress());
                    listener.route(next);
                } catch(Exception e){
                    if(connecting)retryVerification(gen,check);
                    else fail("P2P 路由不可用："+e.getMessage());
                }
            });
        });
    }
    private void retryVerification(int gen, int check) {
        if(connecting)main.postDelayed(()->{if(current(gen)&&verification==check)verify(gen);},500);
    }
    private WifiP2pManager.ActionListener action(String name,Runnable success,int gen) {
        return new WifiP2pManager.ActionListener() {
            @Override public void onSuccess(){if(current(gen))success.run();}
            @Override public void onFailure(int reason){
                if(current(gen))fail(formatFailureMessage(name,reason,isWifiEnabled(),isLocationEnabled()));
            }
        };
    }
    private void invalidate(){verification++;route=null;listener.route(null);}
    public void disconnect() {
        scanSequence++;
        fail("已断开 P2P");
        if(ready()){
            manager.cancelConnect(channel,logAction("断开 cancelConnect"));
            manager.requestGroupInfo(channel,group->{
                if(target==null && group!=null)manager.removeGroup(channel,logAction("断开 removeGroup"));
            });
        }
    }
    public void close() {
        scanSequence++;generation++;closed=true;main.removeCallbacksAndMessages(null);invalidate();context.unregisterReceiver(receiver);
        if(channel!=null) {if(Build.VERSION.SDK_INT>=27)channel.close();channel=null;}
    }
}
