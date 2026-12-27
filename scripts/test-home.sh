#!/usr/bin/env bash
# With HideNav open and the pill hidden, run ANDROID_SERIAL=... scripts/test-home.sh.
# Pixel Launcher logs the selected handler even when a fallback swipe reaches Home.
set -euo pipefail
launcher=com.google.android.apps.nexuslauncher
activity=xyz.draumaz.hidenav/io.github.draumaz.hidenav.MainActivity
gesture_log() {
    adb shell dumpsys activity service "$launcher/com.android.quickstep.TouchInteractionService" |
        awk '/interactionHandler=/ { handler=$0; finish="" } /finishRecentsAnimation: toHome=/ { finish=$0 } END {print handler; print finish}'
}
focus() {
    adb shell dumpsys window | grep 'mCurrentFocus='
}
size=$(adb shell wm size | awk '/size:/ {s=$NF} END {print s}')
[[ $size =~ ^([0-9]+)x([0-9]+)$ ]] || exit 1
width=${BASH_REMATCH[1]}
height=${BASH_REMATCH[2]}
(( height > width )) || { echo 'Use portrait orientation.' >&2; exit 1; }
before=$(gesture_log)
[[ $(focus) == *"$activity"* ]] || { echo 'Open HideNav first.' >&2; exit 1; }
adb shell input swipe "$((width/2))" "$((height-8))" "$((width/2))" "$((height*3/5))" 185
sleep 1
after=$(gesture_log)
echo "$after"
[[ $after != "$before" && $after == *interactionHandler=LauncherSwipeHandlerV2* &&
   $after == *toHome=true* && $(focus) == *"$launcher/"* ]]
