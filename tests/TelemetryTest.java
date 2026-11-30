package coffee.bookoo.brew.watch;

public final class TelemetryTest {
    static int checks;
    static void check(boolean pass) { checks++; if(!pass) throw new AssertionError("check "+checks); }
    static byte[] packet(int unit, int sign) {
        byte[] a={3,11,0, (byte)0xd4, 0x31,(byte)unit,(byte)sign,0,0x4e,0x7a,'-',0, (byte)0xd2,87,0,0,0,0,0,0};
        for(int i=0;i<19;i++) a[19]^=a[i];
        return a;
    }
    public static void main(String[] args) {
        Telemetry.Reading v=Telemetry.decode(packet(1,'+'));
        check(v!=null); check(v.timerMs==54321); check(v.grams==200.90); check(v.flow==-2.10); check(v.battery==87);
        check(Telemetry.decode(packet(2,'-')).grams==-200.90);
        check(Telemetry.decode(packet(1,1)).grams==-200.90);
        check(Telemetry.decode(packet(1,47))==null); check(Telemetry.decode(packet(3,'+'))==null);
        byte[] damaged=packet(1,'+'); damaged[7]^=1; check(Telemetry.decode(damaged)==null);
        check(Telemetry.decode(new byte[19])==null); check(Telemetry.decode(null)==null);
        check(Telemetry.timer(0).equals("0:00")); check(Telemetry.timer(70001).equals("1:10"));
        check(Telemetry.isScaleCandidate(true,null)); check(Telemetry.isScaleCandidate(false,"BOOKOO N"));
        check(!Telemetry.isScaleCandidate(true,"BOOKOO MT80")); check(!Telemetry.isScaleCandidate(false,"BOOKOO"));
        Telemetry.Stats s=new Telemetry.Stats(); check(!s.fresh(1));
        s.accept(0,false); s.accept(100,false); s.accept(200,true); s.accept(310,true);
        check(s.count==4 && s.darkCount==2); check(s.darkRuns==1 && s.longestDarkRun==110);
        s.accept(5000,true); s.accept(5200,true); s.accept(5300,false); s.accept(100,true);
        check(s.count==7 && s.darkCount==4); check(s.darkRuns==2 && s.longestDarkRun==200);
        check(s.gaps==1 && s.longestGap==4690); check(s.fresh(7800) && !s.fresh(7801));
        System.out.println("Telemetry: "+checks+" assertions passed");
    }
}
