package local.astra.settings;
import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.*;

public class Main extends Activity {
    private LinearLayout menu;
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        menu = new LinearLayout(this);
        menu.setOrientation(LinearLayout.VERTICAL);
        menu.setGravity(android.view.Gravity.CENTER);
        setContentView(menu);
        option("Developer options", Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
        option("Android settings", Settings.ACTION_SETTINGS);
        option("About device", Settings.ACTION_DEVICE_INFO_SETTINGS);
        menu.getChildAt(0).requestFocus();
    }
    private void option(String label, String action) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(v -> {
            try {
                startActivity(new Intent(action));
            } catch (android.content.ActivityNotFoundException | SecurityException e) {
                Toast.makeText(this, "This firmware did not allow opening " + label, Toast.LENGTH_LONG).show();
            }
        });
        menu.addView(button);
    }
}
