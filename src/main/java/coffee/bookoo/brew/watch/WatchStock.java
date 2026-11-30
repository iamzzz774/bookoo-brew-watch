package coffee.bookoo.brew.watch;

import java.io.IOException;
import java.math.BigDecimal;

/** Coordinates a confirmed note and its separate, scope-bound inventory side effect. */
final class WatchStock {
    static final int NONE=0, SENT=1, CONFIRMED=2, REVIEW=3;

    static final class Attempt {
        final int state;
        final String revision;
        Attempt(int state,String revision) { this.state=state; this.revision=revision; }
    }

    interface Journal {
        Attempt read();
        void change(int from,int to,String revision);
    }

    interface CurrentScope { boolean valid() throws Exception; }

    private WatchStock() {}

    /** A crash can replay only the original revision, never a debit against a new balance. */
    static int reconcile(CloudClient client, Journal journal, CurrentScope scope,
                         String bean, String cup, BigDecimal dose) throws Exception {
        Attempt prior=journal.read();
        if(prior.state==CONFIRMED || prior.state==REVIEW) return prior.state;
        requireScope(scope);
        CloudClient.StockPlan plan;
        try { plan=client.prepareStock(bean,cup,dose); }
        catch(CloudClient.MissingStock missing) {
            journal.change(prior.state,REVIEW,null);
            return REVIEW;
        }
        if(plan.alreadyApplied()) {
            journal.change(prior.state,CONFIRMED,null);
            return CONFIRMED;
        }
        if(prior.state==SENT && !plan.revision.equals(prior.revision)) {
            journal.change(SENT,REVIEW,null);
            return REVIEW;
        }
        if(prior.state==NONE) journal.change(NONE,SENT,plan.revision);
        requireScope(scope);
        try { client.patchStock(plan); }
        catch(IOException uncertain) {
            // Read back below; on another network failure the durable SENT intent survives.
        }
        if(client.hasStockReceipt(bean,cup,dose)) {
            journal.change(SENT,CONFIRMED,null);
            return CONFIRMED;
        }
        // A later foreground retry may reissue the original CAS only if its revision still matches.
        throw new IOException("Inventory still unconfirmed");
    }

    private static void requireScope(CurrentScope scope) throws Exception {
        if(!scope.valid()) throw new IOException("Cloud connection changed");
    }
}
