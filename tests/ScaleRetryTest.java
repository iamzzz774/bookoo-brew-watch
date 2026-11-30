package coffee.bookoo.brew.watch;

public final class ScaleRetryTest {
    private static int checks;
    private static void check(boolean condition,String label) { checks++; if(!condition) throw new AssertionError(label); }
    public static void main(String[] args) {
        ScaleRetry policy=new ScaleRetry();
        check(policy.ready(0,true,true,false),"first foreground opens with no bean selected");
        check(!policy.ready(0,false,true,false),"background");
        check(!policy.ready(0,true,false,false),"missing permission or radio");
        check(!policy.ready(0,true,true,true),"in-flight dedup");
        long now=0;
        for(long delay:new long[]{12000,20000,32000,45000,45000}) {
            policy.started(now);
            check(!policy.ready(now+delay-1,true,true,false),"wait after bounded miss");
            now+=delay;
            check(policy.ready(now,true,true,false),"rescan when scale becomes available");
        }
        policy.linked();
        policy.disconnectedAt(now);
        check(!policy.ready(now+3999,true,true,false),"recent GATT closure settles");
        check(policy.ready(now+4000,true,true,false),"drop retries in foreground");
        policy.disconnect();
        check(policy.paused() && !policy.ready(now+999999,true,true,false),"explicit pause survives foreground cycles");
        policy.retryNow();
        check(!policy.paused() && policy.ready(now,true,true,false),"status tap releases pause");
        policy.started(now);
        policy.retryNow();
        check(policy.ready(now,true,true,false),"status tap bypasses backoff");
        check(!policy.ready(now,true,true,true),"status tap cannot overlap current attempt");
        System.out.println("Scale retry: "+checks+" assertions passed");
    }
}
