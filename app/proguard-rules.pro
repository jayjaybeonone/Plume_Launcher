-repackageclasses ''
-allowaccessmodification

# Called by reflection in ShizukuAccess.
-keepclassmembers class rikka.shizuku.Shizuku {
    *** newProcess(...);
}
