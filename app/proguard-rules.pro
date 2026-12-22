# kotlinx.serialization : garder les sérialiseurs générés
-keepattributes *Annotation*, InnerClasses
-keepclassmembers @kotlinx.serialization.Serializable class ** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
# noms d'exceptions lisibles dans le journal de diagnostic (sinon « b »)
-keepnames class eu.chauvire.nasphotos.** extends java.lang.Throwable
