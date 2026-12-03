#!/bin/sh
PATH=/system/bin:/system/xbin:/vendor/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin
export PATH LC_ALL=C
section() { echo "@$1"; }
section stat
cat /proc/stat 2>/dev/null
section uptime
cat /proc/uptime 2>/dev/null
section mem
cat /proc/meminfo 2>/dev/null
section df
if [ -d /system ]; then
    df -k /data /system /sdcard 2>/dev/null
    section datafs
    df -k /data 2>/dev/null
else
    df -kP -x tmpfs -x devtmpfs -x squashfs -x overlay 2>/dev/null
fi
section disk
cat /proc/diskstats 2>/dev/null
section net
cat /proc/net/dev 2>/dev/null
section addresses
ip -4 addr show 2>/dev/null
section speeds
for entry in /sys/class/net/*; do
    [ -r "$entry/speed" ] || continue
    speed=$(cat "$entry/speed" 2>/dev/null) || continue
    echo "${entry##*/} $speed"
done
if [ -d /system ] && [ -d /sys/class/net/wlan0 ]; then
    wireless=$(dumpsys wifi 2>/dev/null | grep -Eo -m 1 'Link speed: [0-9]+Mbps' 2>/dev/null)
    if [ -n "$wireless" ]; then
        wireless=${wireless#Link speed: }
        echo "wlan0 ${wireless%Mbps}"
    fi
fi
section sensors
for directory in /sys/class/hwmon/hwmon*; do
    name=$(cat "$directory/name" 2>/dev/null) || continue
    case "$name" in coretemp|k10temp|zenpower|cpu_thermal)
        for entry in "$directory"/temp*_input; do
            value=$(cat "$entry" 2>/dev/null) || continue
            echo "cpu $value"
        done
    esac
done
for zone in /sys/class/thermal/thermal_zone*; do
    kind=$(cat "$zone/type" 2>/dev/null) || continue
    case "$kind" in
        cpu*|CPU*|x86_pkg_temp) name=cpu ;;
        gpu*|GPU*) name=gpu ;;
        battery|Battery) name=battery ;;
        *) continue ;;
    esac
    value=$(cat "$zone/temp" 2>/dev/null) || continue
    echo "$name $value"
done
section gpu
if command -v nvidia-smi >/dev/null 2>&1; then
    nvidia-smi --query-gpu=index,name,utilization.gpu,temperature.gpu --format=csv,noheader,nounits 2>/dev/null
fi
for entry in /sys/class/drm/card[0-9]*/device/gpu_busy_percent; do
    value=$(cat "$entry" 2>/dev/null) || continue
    path=${entry%/device/gpu_busy_percent}
    temp=
    for sensor in "$path"/device/hwmon/hwmon*/temp1_input; do
        temp=$(cat "$sensor" 2>/dev/null) || continue
        break
    done
    echo "${path##*/},${path##*/},$value,$temp"
done
if [ -d /sys/class/kgsl/kgsl-3d0 ]; then
    value=$(cat /sys/class/kgsl/kgsl-3d0/gpu_busy_percentage 2>/dev/null)
    temp=$(cat /sys/class/kgsl/kgsl-3d0/temp 2>/dev/null)
    echo "0,Adreno,$value,$temp"
fi
section battery
for item in capacity status temp; do
    value=$(cat "/sys/class/power_supply/battery/$item" 2>/dev/null) || continue
    echo "$item $value"
done
