package dev.farfield.server.generation;
/** Stable bounded priority: native jobs win inside an eight-task cohort, older coarse work still progresses. */
public final class FastWorkOrder {
 private FastWorkOrder(){}
 public static int compare(int a,long sa,int b,long sb){int group=Long.compare(sa/8,sb/8);if(group!=0)return group;int priority=Integer.compare(a,b);return priority!=0?priority:Long.compare(sa,sb);}
}
