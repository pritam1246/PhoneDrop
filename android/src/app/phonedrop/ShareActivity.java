package app.phonedrop;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Parcelable;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/** "Send to Mac" in Android's Share menu: sends shared links, text and files without opening the app. */
public class ShareActivity extends Activity {

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        final String token = Mac.token(this);
        if (token == null) {
            toast("Open PhoneDrop once to pair with your Mac first");
            startActivity(new Intent(this, MainActivity.class));
            finish();
            return;
        }

        Intent in = getIntent();
        final List<Uri> files = new ArrayList<>();
        if (Intent.ACTION_SEND_MULTIPLE.equals(in.getAction())) {
            ArrayList<Parcelable> list = in.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) for (Parcelable p : list) if (p instanceof Uri) files.add((Uri) p);
        } else {
            Parcelable p = in.getParcelableExtra(Intent.EXTRA_STREAM);
            if (p instanceof Uri) files.add((Uri) p);
        }
        CharSequence t = in.getCharSequenceExtra(Intent.EXTRA_TEXT);
        final String text = files.isEmpty() && t != null ? t.toString().trim() : null;

        if (files.isEmpty() && (text == null || text.isEmpty())) {
            toast("Nothing to send");
            finish();
            return;
        }

        toast("Sending to Mac…");
        new Thread(() -> {
            String msg;
            Mac.Found mac = Mac.find(this, 6000);
            if (mac == null) {
                msg = "Couldn't find your Mac. Is PhoneDrop running and are you on the same Wi-Fi?";
            } else if (!mac.paired) {
                Mac.forget(this);
                msg = "Your Mac doesn't recognise this phone any more. Open PhoneDrop to pair again.";
            } else {
                try {
                    if (text != null) {
                        Mac.sendText(mac.base, token, text);
                        msg = "Sent — copied on your Mac";
                    } else {
                        for (Uri u : files) Mac.sendFile(this, mac.base, token, u);
                        msg = files.size() == 1 ? "File sent to Mac" : files.size() + " files sent to Mac";
                    }
                } catch (Exception e) {
                    msg = "Sending failed: " + e.getMessage();
                }
            }
            final String m = msg;
            runOnUiThread(() -> { toast(m); finish(); });
        }).start();
    }

    private void toast(String s) { Toast.makeText(getApplicationContext(), s, Toast.LENGTH_LONG).show(); }
}
