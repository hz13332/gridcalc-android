# GridCalc Release R8: keep only Android entry/custom XML constructors.
# Internal methods remain shrinkable when referenced normally by Kotlin code.
-keep public class cn.gridcalc.gridcalc.MainActivity {
    public <init>();
}
-keep public class cn.gridcalc.gridcalc.MktView {
    public <init>(...);
}
-keep public class cn.gridcalc.gridcalc.SegTrack {
    public <init>(...);
}
