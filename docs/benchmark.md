# Screen video performance

Version 0.1.1 targets up to 30 FPS at 540 pixels wide. Static screens can produce far fewer frames. WebRTC adjusts to link capacity with a 1.5 Mbps video target ceiling and prioritizes stable screen dimensions so command coordinates remain usable.

To repeat the scrolling benchmark on a dedicated test phone, set `ANDROID_SERIAL` first. The debug app and test package are separate from the signed app.

```sh
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -e class inc.fun.joyride.skydive.LoopbackTest -e motion 30,15,30,15,30 inc.fun.joyride.debug.test/androidx.test.runner.AndroidJUnitRunner
adb logcat -d -s SkyMotion:I
```

The test renders a 540 × 1212 scrolling list at 60 FPS into a local WebRTC texture. Each requested rate gets two seconds of warmup and six seconds of measurement. The receiver samples a frame number every fourth frame to measure elapsed time from drawing through decode. Video payload rates exclude protocol overhead. Results on a stock Pixel 10a with the final sender settings were as follows.

| FPS limit | Decoded FPS | 95th percentile frame gap | Median frame age | Video Mbps |
| --- | --- | --- | --- | --- |
| 15 | 15.0 | 69–78 ms | 65 ms | 0.23–0.29 |
| 30 | 29.9–30.2 | 38–45 ms | 65–68 ms | 1.10–1.19 |

This measures local video delivery. A separate live typed run reached Clock with a first encoded frame at 1.39 seconds and a peak of 24 usable frames in one second. The end-of-session log counts encoded frames eligible for commands in one-second buckets. The server's processing rate, battery cost and speech-to-action latency remain unmeasured.
