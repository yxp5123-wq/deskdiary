#!/bin/sh
export LC_ALL=C
section() { printf '@%s\n' "$1"; }
section cpu
/usr/bin/top -l 2 -n 0 -s 1 | /usr/bin/grep 'CPU usage:'
section boot
/usr/sbin/sysctl -n kern.boottime
section df
/bin/df -kP
section apfs
/usr/sbin/diskutil apfs list -plist 2>/dev/null
section net
/usr/sbin/netstat -ibn
section addresses
/sbin/ifconfig
section disk
/usr/sbin/ioreg -a -r -c IOBlockStorageDriver -d 1
section gpu
/usr/sbin/ioreg -r -c IOAccelerator -d 1 | /usr/bin/grep 'PerformanceStatistics'
section temperatures
probe="$HOME/.local/libexec/deskdiary/mac-temperature"
if [ -x "$probe" ]; then
    "$probe" 2>/dev/null || :
fi
