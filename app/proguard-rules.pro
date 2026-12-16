# Copyright (C) 2026 TingYuNya
#
# This program is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
#
# This program is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty of
# MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
# GNU General Public License for more details.
#
# You should have received a copy of the GNU General Public License
# along with this program.  If not, see <https://www.gnu.org/licenses/>.

# ------------------------------------------------------------------------------
# TDLib (org.drinkless.tdlib) JNI rules
# libtdjni.so looks up TdApi classes, constructors, and fields by exact name via JNI.
# Keep Client, TdApi core/update types, and all concrete subtypes of any reachable
# non-Function TdApi$Object hierarchy, while letting R8 strip unused TdApi$Function requests.
# ------------------------------------------------------------------------------
-keep class org.drinkless.tdlib.Client { *; }
-keep class org.drinkless.tdlib.Client$* { *; }
-keep class org.drinkless.tdlib.TdApi { *; }
-keep class org.drinkless.tdlib.TdApi$Object { *; }
-keep class org.drinkless.tdlib.TdApi$Function { *; }
-keep class org.drinkless.tdlib.TdApi$Error { *; }
-keep class org.drinkless.tdlib.TdApi$Ok { *; }
-keep class org.drinkless.tdlib.TdApi$User { *; }
-keep class org.drinkless.tdlib.TdApi$AddedProxies { *; }
-keep class org.drinkless.tdlib.TdApi$AddedProxy { *; }
-keep class org.drinkless.tdlib.TdApi$Seconds { *; }
-keep class org.drinkless.tdlib.TdApi$OptionValue { *; }
-keep class org.drinkless.tdlib.TdApi$Update { *; }
-keep class * extends org.drinkless.tdlib.TdApi$Update { *; }

# Keep exact fields, constructors, and getConstructor() for every reachable TdApi$Object
# (including reachable TdApi$Function requests) and every concrete subclass of any reachable
# abstract TdApi$Object hierarchy, without allowshrinking (which strips JNI-read fields in R8 full mode).
-if class !org.drinkless.tdlib.TdApi$Object, !org.drinkless.tdlib.TdApi$Function, org.drinkless.tdlib.TdApi$* extends org.drinkless.tdlib.TdApi$Object
-keep class org.drinkless.tdlib.TdApi$<1> {
    <fields>;
    <init>(...);
    public int getConstructor();
}
-if abstract class !org.drinkless.tdlib.TdApi$Object, !org.drinkless.tdlib.TdApi$Function, org.drinkless.tdlib.TdApi$* extends org.drinkless.tdlib.TdApi$Object
-keep class * extends org.drinkless.tdlib.TdApi$<1> {
    <fields>;
    <init>(...);
    public int getConstructor();
}

# ------------------------------------------------------------------------------
# Android 15+ (API 35) foreground service timeout callback
# Must use -keep class so R8 full mode does not vertically merge BackupForegroundService.
# ------------------------------------------------------------------------------
-keep class com.local.tgphotosync.BackupForegroundService {
    public void onTimeout(int, int);
}

# ------------------------------------------------------------------------------
# Shizuku & AIDL cross-process recorder file service
# RecorderFileService is instantiated reflectively inside the Shizuku shell process.
# ------------------------------------------------------------------------------
-keep class com.local.tgphotosync.RecorderFileService { *; }
-keep class com.local.tgphotosync.IRecorderFiles { *; }
-keep class com.local.tgphotosync.IRecorderFiles$** { *; }
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn moe.shizuku.**

# ------------------------------------------------------------------------------
# App widgets, ViewModels, and reflective platform APIs
# ------------------------------------------------------------------------------
-keep class com.local.tgphotosync.widget.TgPhotoLyWidgetProvider { *; }
-keep class com.local.tgphotosync.widget.TgPhotoLyWidgetPauseReceiver { *; }
-keepclassmembers class * extends androidx.lifecycle.ViewModel {
    public <init>();
}
# Android 16 (API 36) setShortCriticalText is invoked reflectively on framework Notification$Builder.
-dontwarn android.app.Notification$Builder
