package botpilot.smoke;

public final class HostedBotSmokeActivity extends android.app.Activity {
    @Override public void onCreate(android.os.Bundle state) {
        super.onCreate(state);
        desu.inugram.helpers.privatenet.HostedBotPilotDialog.showSynthetic(this);
    }
}
