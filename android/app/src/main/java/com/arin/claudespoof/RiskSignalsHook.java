package com.arin.claudespoof;

import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.NetworkCapabilities;
import android.net.ProxyInfo;
import android.net.Uri;
import android.os.Build;
import android.telephony.AccessNetworkConstants;
import android.telephony.NetworkRegistrationInfo;
import android.telephony.ServiceState;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * device_check_token 使用的标准 Android 网络 / SIM API。
 *
 * 这里只修改 Claude 进程内 Java API 的可见结果，不创建虚拟 SIM、VPN 或 Wi-Fi。
 * 隐藏 VPN 接口与隐藏默认代理拆分为独立开关，均默认关闭，避免误伤使用系统 HTTP 代理的用户。
 */
final class RiskSignalsHook {
    private final MainHook owner;
    private final ThreadLocal<Boolean> bypassTransportHook = new ThreadLocal<>();

    RiskSignalsHook(MainHook owner) {
        this.owner = owner;
    }

    void hookAll() {
        hookTelephony();
        hookSubscriptionManager();
        hookSubscriptionInfo();
        hookServiceState();
        hookNetworkRegistrationInfo();
        hookNetworkCapabilities();
        hookLinkProperties();
        hookProxy();
        hookNetworkInterfaces();
    }

    private abstract static class ResultHook extends XC_MethodHook {
        @Override
        protected final void afterHookedMethod(MethodHookParam param) {
            if (param.hasThrowable()) return;
            apply(param);
        }

        abstract void apply(MethodHookParam param);
    }

    private void hookTelephony() {
        owner.safe("risk.TelephonyManager", new Runnable() {
            @Override
            public void run() {
                ResultHook roaming = new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (s.enabled) param.setResult(false);
                    }
                };
                XposedBridge.hookAllMethods(TelephonyManager.class, "isNetworkRoaming", roaming);
                XposedBridge.hookAllMethods(TelephonyManager.class, "isDataRoamingEnabled", roaming);
                XposedBridge.hookAllMethods(TelephonyManager.class, "hasIccCard", new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (!s.enabled) return;
                        if (param.args.length == 1 && param.args[0] instanceof Integer) {
                            int slot = (Integer) param.args[0];
                            param.setResult(slot == 0 && s.simPresent);
                        } else {
                            param.setResult(s.simPresent);
                        }
                    }
                });
                XposedBridge.hookAllMethods(TelephonyManager.class, "getSimState", new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (!s.enabled) return;
                        if (param.args.length == 1 && param.args[0] instanceof Integer) {
                            int slot = (Integer) param.args[0];
                            if (slot < 0) {
                                param.setResult(TelephonyManager.SIM_STATE_UNKNOWN);
                            } else if (slot == 0) {
                                param.setResult(s.simPresent
                                        ? TelephonyManager.SIM_STATE_READY
                                        : TelephonyManager.SIM_STATE_ABSENT);
                            } else {
                                param.setResult(TelephonyManager.SIM_STATE_ABSENT);
                            }
                        } else {
                            param.setResult(s.simPresent
                                    ? TelephonyManager.SIM_STATE_READY
                                    : TelephonyManager.SIM_STATE_ABSENT);
                        }
                    }
                });
                ResultHook networkType = new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (s.enabled) {
                            param.setResult(s.simPresent
                                    ? s.networkType : TelephonyManager.NETWORK_TYPE_UNKNOWN);
                        }
                    }
                };
                hookAllMethodsIfPresent(TelephonyManager.class, "getDataNetworkType", networkType);
                hookAllMethodsIfPresent(TelephonyManager.class, "getVoiceNetworkType", networkType);
                if (Build.VERSION.SDK_INT >= 29) {
                    XposedBridge.hookAllMethods(TelephonyManager.class, "getSimSpecificCarrierId", new ResultHook() {
                        @Override
                        void apply(MethodHookParam param) {
                            ConfigSnapshot s = owner.getConfig();
                            if (s.enabled) {
                                param.setResult(s.simPresent
                                        ? s.carrierId : TelephonyManager.UNKNOWN_CARRIER_ID);
                            }
                        }
                    });
                    XposedBridge.hookAllMethods(TelephonyManager.class, "getCardIdForDefaultEuicc", new ResultHook() {
                        @Override
                        void apply(MethodHookParam param) {
                            ConfigSnapshot s = owner.getConfig();
                            if (s.enabled && !s.simPresent) {
                                param.setResult(TelephonyManager.UNSUPPORTED_CARD_ID);
                            }
                        }
                    });
                }
                if (Build.VERSION.SDK_INT >= 30) {
                    XposedBridge.hookAllMethods(TelephonyManager.class, "getActiveModemCount", new ResultHook() {
                        @Override
                        void apply(MethodHookParam param) {
                            ConfigSnapshot s = owner.getConfig();
                            // 无 SIM 的真机仍保留蜂窝硬件基带计数，不强行改为 0（仅纯 Wi-Fi 平板为 0）。
                            if (s.enabled && s.simPresent) {
                                param.setResult(1);
                            }
                        }
                    });
                }
                // TAC / MMS UA / radio firmware are physical device values. Returning values
                // from another model would contradict KeyStore and hardware attestation.
            }
        });
    }

    private void hookSubscriptionManager() {
        owner.safe("risk.SubscriptionManager", new Runnable() {
            @Override
            public void run() {
                XposedBridge.hookAllMethods(SubscriptionManager.class,
                        "getActiveSubscriptionInfoList", new ResultHook() {
                            @Override
                            void apply(MethodHookParam param) {
                                ConfigSnapshot s = owner.getConfig();
                                if (s.enabled && !s.simPresent) {
                                    param.setResult(Collections.emptyList());
                                }
                            }
                        });
                XposedBridge.hookAllMethods(SubscriptionManager.class,
                        "getActiveSubscriptionInfoCount", new ResultHook() {
                            @Override
                            void apply(MethodHookParam param) {
                                ConfigSnapshot s = owner.getConfig();
                                if (s.enabled && !s.simPresent) {
                                    param.setResult(0);
                                }
                            }
                        });
                ResultHook nullWhenAbsent = new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (s.enabled && !s.simPresent) {
                            param.setResult(null);
                        }
                    }
                };
                XposedBridge.hookAllMethods(SubscriptionManager.class,
                        "getActiveSubscriptionInfo", nullWhenAbsent);
                XposedBridge.hookAllMethods(SubscriptionManager.class,
                        "getActiveSubscriptionInfoForSimSlotIndex", nullWhenAbsent);
            }
        });
    }

    private void hookSubscriptionInfo() {
        owner.safe("risk.SubscriptionInfo", new Runnable() {
            @Override
            public void run() {
                if (Build.VERSION.SDK_INT < 29) return;
                XposedBridge.hookAllMethods(SubscriptionInfo.class, "getCardId", new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (s.enabled && !s.simPresent) {
                            param.setResult(TelephonyManager.UNSUPPORTED_CARD_ID);
                        }
                    }
                });
                XposedBridge.hookAllMethods(SubscriptionInfo.class, "getSpecificCarrierId", new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (s.enabled) {
                            param.setResult(s.simPresent
                                    ? s.carrierId : TelephonyManager.UNKNOWN_CARRIER_ID);
                        }
                    }
                });
                XposedBridge.hookAllMethods(SubscriptionInfo.class, "getSpecificCarrierIdName", new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (s.enabled) param.setResult(s.simPresent ? s.carrierName : "");
                    }
                });
                XposedBridge.hookAllMethods(SubscriptionInfo.class, "isOpportunistic", new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (s.enabled) param.setResult(false);
                    }
                });
            }
        });
    }

    private void hookServiceState() {
        owner.safe("risk.ServiceState", new Runnable() {
            @Override
            public void run() {
                XposedBridge.hookAllMethods(ServiceState.class, "getRoaming", new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (s.enabled) param.setResult(false);
                    }
                });
                ResultHook serviceOperator = new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (s.enabled) param.setResult(s.simPresent ? s.carrierName : "");
                    }
                };
                XposedBridge.hookAllMethods(ServiceState.class, "getOperatorAlphaLong", serviceOperator);
                XposedBridge.hookAllMethods(ServiceState.class, "getOperatorAlphaShort", serviceOperator);
                XposedBridge.hookAllMethods(ServiceState.class, "getOperatorNumeric", new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (s.enabled) param.setResult(s.simPresent ? s.mccMnc : "");
                    }
                });
                XposedBridge.hookAllMethods(ServiceState.class, "getState", new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (s.enabled) {
                            param.setResult(s.simPresent
                                    ? ServiceState.STATE_IN_SERVICE : ServiceState.STATE_POWER_OFF);
                        }
                    }
                });
                if (Build.VERSION.SDK_INT >= 28) {
                    XposedBridge.hookAllMethods(ServiceState.class, "getDuplexMode", new ResultHook() {
                        @Override
                        void apply(MethodHookParam param) {
                            ConfigSnapshot s = owner.getConfig();
                            if (s.enabled) {
                                param.setResult(s.simPresent
                                        ? ServiceState.DUPLEX_MODE_FDD
                                        : ServiceState.DUPLEX_MODE_UNKNOWN);
                            }
                        }
                    });
                }
                XposedBridge.hookAllMethods(ServiceState.class, "getIsManualSelection", new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (s.enabled) param.setResult(false);
                    }
                });
                if (Build.VERSION.SDK_INT >= 30) {
                    ResultHook emptyRegListWhenAbsent = new ResultHook() {
                        @Override
                        void apply(MethodHookParam param) {
                            ConfigSnapshot s = owner.getConfig();
                            if (s.enabled && !s.simPresent) {
                                param.setResult(Collections.emptyList());
                            }
                        }
                    };
                    hookAllMethodsIfPresent(ServiceState.class,
                            "getNetworkRegistrationInfoList", emptyRegListWhenAbsent);
                    hookAllMethodsIfPresent(ServiceState.class,
                            "getNetworkRegistrationInfoListForDomain", emptyRegListWhenAbsent);
                    hookAllMethodsIfPresent(ServiceState.class,
                            "getNetworkRegistrationInfoListForTransportType", emptyRegListWhenAbsent);
                    hookAllMethodsIfPresent(ServiceState.class, "getNetworkRegistrationInfo", new ResultHook() {
                        @Override
                        void apply(MethodHookParam param) {
                            ConfigSnapshot s = owner.getConfig();
                            if (s.enabled && !s.simPresent) param.setResult(null);
                        }
                    });
                    ResultHook falseRoaming = new ResultHook() {
                        @Override
                        void apply(MethodHookParam param) {
                            ConfigSnapshot s = owner.getConfig();
                            if (s.enabled) param.setResult(false);
                        }
                    };
                    hookAllMethodsIfPresent(ServiceState.class, "getDataRoaming", falseRoaming);
                    hookAllMethodsIfPresent(ServiceState.class, "getVoiceRoaming", falseRoaming);
                }
            }
        });
    }

    private void hookNetworkRegistrationInfo() {
        owner.safe("risk.NetworkRegistrationInfo", new Runnable() {
            @Override
            public void run() {
                if (Build.VERSION.SDK_INT < 30) return;
                XposedBridge.hookAllMethods(NetworkRegistrationInfo.class,
                        "getAccessNetworkTechnology", new ResultHook() {
                            @Override
                            void apply(MethodHookParam param) {
                                ConfigSnapshot s = owner.getConfig();
                                if (!s.enabled || !isWwan(param.thisObject)) return;
                                param.setResult(s.simPresent
                                        ? s.networkType : TelephonyManager.NETWORK_TYPE_UNKNOWN);
                            }
                        });
                XposedBridge.hookAllMethods(NetworkRegistrationInfo.class,
                        "getRegisteredPlmn", new ResultHook() {
                            @Override
                            void apply(MethodHookParam param) {
                                ConfigSnapshot s = owner.getConfig();
                                if (!s.enabled || !isWwan(param.thisObject)) return;
                                param.setResult(s.simPresent ? s.mccMnc : null);
                            }
                        });
                ResultHook roaming = new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (s.enabled && isWwan(param.thisObject)) param.setResult(false);
                    }
                };
                hookAllMethodsIfPresent(NetworkRegistrationInfo.class, "isRoaming", roaming);
                hookAllMethodsIfPresent(NetworkRegistrationInfo.class, "isNetworkRoaming", roaming);
                ResultHook registered = new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (s.enabled && isWwan(param.thisObject)) param.setResult(s.simPresent);
                    }
                };
                hookAllMethodsIfPresent(NetworkRegistrationInfo.class, "isRegistered", registered);
                hookAllMethodsIfPresent(NetworkRegistrationInfo.class, "isNetworkRegistered", registered);
                ResultHook searching = new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (s.enabled && isWwan(param.thisObject)) param.setResult(false);
                    }
                };
                hookAllMethodsIfPresent(NetworkRegistrationInfo.class, "isSearching", searching);
                hookAllMethodsIfPresent(NetworkRegistrationInfo.class, "isNetworkSearching", searching);
            }
        });
    }

    private void hookNetworkCapabilities() {
        owner.safe("risk.NetworkCapabilities", new Runnable() {
            @Override
            public void run() {
                XposedBridge.hookAllMethods(NetworkCapabilities.class, "hasCapability", new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (s.enabled && s.hideVpn && param.args.length == 1
                                && Integer.valueOf(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).equals(param.args[0])
                                && isRawVpn(param.thisObject)) {
                            param.setResult(true);
                        }
                    }
                });
                hookAllMethodsIfPresent(NetworkCapabilities.class, "getCapabilities", new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (!s.enabled || !s.hideVpn) return;
                        int[] original = (int[]) param.getResult();
                        if (original == null || !isRawVpn(param.thisObject)) return;
                        for (int capability : original) {
                            if (capability == NetworkCapabilities.NET_CAPABILITY_NOT_VPN) return;
                        }
                        int[] copy = Arrays.copyOf(original, original.length + 1);
                        copy[copy.length - 1] = NetworkCapabilities.NET_CAPABILITY_NOT_VPN;
                        param.setResult(copy);
                    }
                });
                XposedBridge.hookAllMethods(NetworkCapabilities.class, "hasTransport", new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        if (Boolean.TRUE.equals(bypassTransportHook.get())) return;
                        ConfigSnapshot s = owner.getConfig();
                        if (!s.enabled || !s.hideVpn || param.args.length != 1
                                || !(param.args[0] instanceof Integer)) return;
                        int transport = (Integer) param.args[0];
                        if (transport == NetworkCapabilities.TRANSPORT_VPN) {
                            param.setResult(false);
                        } else if (transport == NetworkCapabilities.TRANSPORT_WIFI
                                && param.thisObject instanceof NetworkCapabilities) {
                            NetworkCapabilities caps = (NetworkCapabilities) param.thisObject;
                            if (hasRawTransport(caps, NetworkCapabilities.TRANSPORT_VPN)
                                    && !hasOtherRealTransport(caps)) {
                                param.setResult(true);
                            }
                        }
                    }
                });
                hookAllMethodsIfPresent(NetworkCapabilities.class, "getTransportTypes", new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (!s.enabled || !s.hideVpn) return;
                        int[] original = (int[]) param.getResult();
                        if (original == null) return;
                        boolean vpn = false;
                        List<Integer> filtered = new ArrayList<>(original.length);
                        for (int transport : original) {
                            if (transport == NetworkCapabilities.TRANSPORT_VPN) {
                                vpn = true;
                            } else {
                                filtered.add(transport);
                            }
                        }
                        if (!vpn) return;
                        if (filtered.isEmpty()) {
                            filtered.add(NetworkCapabilities.TRANSPORT_WIFI);
                        }
                        int[] result = new int[filtered.size()];
                        for (int i = 0; i < result.length; i++) result[i] = filtered.get(i);
                        param.setResult(result);
                    }
                });
            }
        });
    }

    private void hookLinkProperties() {
        owner.safe("risk.LinkProperties", new Runnable() {
            @Override
            public void run() {
                XposedBridge.hookAllMethods(LinkProperties.class, "getHttpProxy", new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (s.enabled && s.hideProxy) param.setResult(null);
                    }
                });
                XposedBridge.hookAllMethods(LinkProperties.class, "getInterfaceName", new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (s.enabled && s.hideVpn && looksLikeTunnel((String) param.getResult())) {
                            param.setResult(resolveFallbackInterfaceName());
                        }
                    }
                });
            }
        });
    }

    private void hookProxy() {
        owner.safe("risk.Proxy", new Runnable() {
            @Override
            public void run() {
                XposedBridge.hookAllMethods(ConnectivityManager.class, "getDefaultProxy", new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (s.enabled && s.hideProxy) param.setResult(null);
                    }
                });
                XposedBridge.hookAllMethods(ProxyInfo.class, "getHost", new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (s.enabled && s.hideProxy) param.setResult(null);
                    }
                });
                XposedBridge.hookAllMethods(ProxyInfo.class, "getPort", new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (s.enabled && s.hideProxy) param.setResult(-1);
                    }
                });
                XposedBridge.hookAllMethods(ProxyInfo.class, "getPacFileUrl", new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (s.enabled && s.hideProxy) param.setResult(Uri.EMPTY);
                    }
                });
            }
        });
    }

    private void hookNetworkInterfaces() {
        owner.safe("risk.NetworkInterface", new Runnable() {
            @Override
            public void run() {
                XposedBridge.hookAllMethods(NetworkInterface.class, "getByInetAddress", new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (!s.enabled || !s.hideVpn) return;
                        NetworkInterface result = (NetworkInterface) param.getResult();
                        if (result != null && looksLikeTunnel(result.getName())) {
                            param.setResult(null);
                        }
                    }
                });
                XposedBridge.hookAllMethods(NetworkInterface.class, "getByName", new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (!s.enabled || !s.hideVpn || param.args.length != 1
                                || !(param.args[0] instanceof String)) return;
                        if (looksLikeTunnel((String) param.args[0])) {
                            param.setResult(null);
                        }
                    }
                });
                XposedBridge.hookAllMethods(NetworkInterface.class, "getNetworkInterfaces", new ResultHook() {
                    @Override
                    void apply(MethodHookParam param) {
                        ConfigSnapshot s = owner.getConfig();
                        if (!s.enabled || !s.hideVpn) return;
                        @SuppressWarnings("unchecked")
                        Enumeration<NetworkInterface> original =
                                (Enumeration<NetworkInterface>) param.getResult();
                        if (original == null) return;
                        List<NetworkInterface> filtered = new ArrayList<>();
                        for (NetworkInterface item : Collections.list(original)) {
                            try {
                                if (!looksLikeTunnel(item.getName())) filtered.add(item);
                            } catch (Throwable ignored) {
                                filtered.add(item);
                            }
                        }
                        param.setResult(Collections.enumeration(filtered));
                    }
                });
            }
        });
    }

    private boolean isRawVpn(Object target) {
        return target instanceof NetworkCapabilities
                && hasRawTransport((NetworkCapabilities) target, NetworkCapabilities.TRANSPORT_VPN);
    }

    private boolean hasOtherRealTransport(NetworkCapabilities caps) {
        return hasRawTransport(caps, NetworkCapabilities.TRANSPORT_CELLULAR)
                || hasRawTransport(caps, NetworkCapabilities.TRANSPORT_WIFI)
                || hasRawTransport(caps, NetworkCapabilities.TRANSPORT_ETHERNET)
                || hasRawTransport(caps, NetworkCapabilities.TRANSPORT_BLUETOOTH);
    }

    private boolean hasRawTransport(NetworkCapabilities caps, int transport) {
        Boolean prev = bypassTransportHook.get();
        bypassTransportHook.set(Boolean.TRUE);
        try {
            return caps.hasTransport(transport);
        } finally {
            if (Boolean.TRUE.equals(prev)) {
                bypassTransportHook.set(Boolean.TRUE);
            } else {
                bypassTransportHook.remove();
            }
        }
    }

    private static boolean isWwan(Object info) {
        if (Build.VERSION.SDK_INT < 30 || !(info instanceof NetworkRegistrationInfo)) {
            return false;
        }
        return ((NetworkRegistrationInfo) info).getTransportType()
                == AccessNetworkConstants.TRANSPORT_TYPE_WWAN;
    }

    private static String resolveFallbackInterfaceName() {
        try {
            NetworkInterface wlan = NetworkInterface.getByName("wlan0");
            if (wlan != null && wlan.isUp() && wlan.getInetAddresses().hasMoreElements()) {
                return "wlan0";
            }
            Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
            if (all != null) {
                while (all.hasMoreElements()) {
                    NetworkInterface nif = all.nextElement();
                    String name = nif.getName();
                    if (name == null || nif.isLoopback() || !nif.isUp() || looksLikeTunnel(name)) {
                        continue;
                    }
                    if (nif.getInetAddresses().hasMoreElements()) {
                        return name;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "wlan0";
    }

    private static boolean looksLikeTunnel(String name) {
        if (name == null) return false;
        String value = name.toLowerCase(Locale.ROOT);
        return value.startsWith("tun") || value.startsWith("ppp")
                || value.startsWith("wg") || value.startsWith("ipsec");
    }

    private void hookAllMethodsIfPresent(Class<?> type, String name, XC_MethodHook callback) {
        for (Method method : type.getDeclaredMethods()) {
            if (method.getName().equals(name) && Modifier.isPublic(method.getModifiers())) {
                XposedBridge.hookMethod(method, callback);
            }
        }
    }
}
