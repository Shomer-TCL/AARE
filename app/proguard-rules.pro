# Protobuf lite (aap): generated messages are read reflectively by name.
-keep class * extends com.google.protobuf.GeneratedMessageLite { <fields>; }
-dontwarn com.google.protobuf.**
# Hidden framework classes reached by reflection are not ours: nothing to keep.
