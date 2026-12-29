# What ProGuard may leave out of the packages, see slim.py. Nothing is renamed or rewritten, only unused parts are left out.
-dontoptimize
-dontobfuscate
-dontprocesskotlinmetadata
-keepattributes *
-forceprocessing

# Libraries that Flyway, Logback, coroutines and Skiko can work with, but that UniVPN doesn't have. Anything else that is missing stops the build.
-dontwarn lombok.**,jakarta.**,tools.jackson.**,com.fasterxml.jackson.**,org.apache.**,org.osgi.**,org.jboss.**,org.tukaani.**,org.jline.**
-dontwarn org.codehaus.mojo.**,android.annotation.**
# Method handles, and parts of a class that its version for this Java no longer uses.
-dontwarn com.jetbrains.JBR,org.bouncycastle.jcajce.provider.symmetric.util.ChaCha20SpecUtil$*
-dontnote **

# Everything stays whole, except for the libraries below. The start of the program is part of it.
-keep class !androidx.**,!kotlinx.**,!org.bouncycastle.**,** { *; }

# --- Compose, coroutines and the like: only what UniVPN reaches.
-keepclassmembers enum * { public static **[] values(); public static ** valueOf(java.lang.String); }
# Found by name while the program runs.
-keep class kotlinx.coroutines.swing.** { *; }
# Classes of UniVPN name these as the place they come from.
-keep class kotlinx.coroutines.flow.FlowKt__*
-keepclassmembers class kotlinx.coroutines.** { volatile <fields>; }
-keepclassmembers class androidx.** { volatile <fields>; }

# --- BouncyCastle, for SSH. Java asks for its algorithms by name, so all that it offers stays.
-keep class org.bouncycastle.jcajce.provider.** { *; }
-keep class org.bouncycastle.jce.provider.** { *; }
-keep class org.bouncycastle.pqc.jcajce.provider.** { *; }
-keepclassmembers class org.bouncycastle.** { *; }
