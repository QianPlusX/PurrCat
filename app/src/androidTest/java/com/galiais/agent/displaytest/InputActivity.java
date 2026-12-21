package com.galiais.agent.displaytest;

import android.app.Activity;
import android.os.Bundle;
import android.text.TextWatcher;
import android.text.Editable;
import android.view.Display;
import android.view.WindowManager;
import android.widget.EditText;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

public class InputActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        EditText input = new EditText(this);
        int displayId = getDisplay().getDisplayId();
        if (displayId == Display.DEFAULT_DISPLAY) {
            input.setShowSoftInputOnFocus(false);
        } else {
            getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        }
        setContentView(input);
        input.requestFocus();
        String name = "display-" + displayId;
        input.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) {}
            public void afterTextChanged(Editable value) {
                try (FileOutputStream file = openFileOutput(name, MODE_PRIVATE)) {
                    file.write(value.toString().getBytes(StandardCharsets.UTF_8));
                } catch (java.io.IOException failure) { throw new IllegalStateException(failure); }
            }
        });
        input.setText("");
    }
}
