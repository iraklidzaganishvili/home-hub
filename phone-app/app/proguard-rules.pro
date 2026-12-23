# R8 rules for the released app. Compose, WorkManager, DataStore and okhttp bring their own; classes named in the
# manifest are kept by the build. Only what this app itself reaches by name goes here.

# Crash reports that can be read back with mapping.txt.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# libikowhisper.so finds its functions by class and method name (Java_com_ikohub_voice_LocalWhisper_native...).
-keep class com.ikohub.voice.LocalWhisper { native <methods>; }

# WorkManager keeps a worker's class name in its database: a phone that updates still has the old name in there.
-keep class com.ikohub.notify.HubAlertWorker { <init>(...); }
-keep class com.ikohub.claude.ClaudeUsageWorker { <init>(...); }
