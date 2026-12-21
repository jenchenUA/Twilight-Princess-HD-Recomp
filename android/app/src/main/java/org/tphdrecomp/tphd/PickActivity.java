package org.tphdrecomp.tphd;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

// Adds a Cemu pack folder or a Vulkan driver from Android's file picker, for the drawer over the game
// (GameDrawer). A transparent screen of its own: the game's activity is singleInstance, which does not get
// a picker's result reliably.
public class PickActivity extends Activity {
    static final String PACK = "org.tphdrecomp.tphd.PICK_PACK", DRIVER = "org.tphdrecomp.tphd.PICK_DRIVER";

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (saved != null) return;  // the picker is open already
        startActivityForResult(PACK.equals(getIntent().getAction()) ? new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            : new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 1);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null) { finish(); return; }
        Uri uri = data.getData();
        boolean pack = PACK.equals(getIntent().getAction());
        if (pack) Toast.makeText(this, R.string.packs_copying, Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String text;
            try {
                if (pack) {
                    int[] added = CemuPacks.importTree(this, uri);
                    text = getString(R.string.packs_added, added[0], added[1]);
                } else {
                    VulkanDrivers.Driver d = VulkanDrivers.install(this, uri);
                    VulkanDrivers.select(this, d);
                    text = getString(R.string.driver_installed, d.label());
                }
            } catch (Exception e) {
                text = String.valueOf(e.getMessage());
            }
            String done = text;
            runOnUiThread(() -> {
                Toast.makeText(this, done, Toast.LENGTH_LONG).show();
                finish();  // the game comes back and the drawer shows its page again
            });
        }, "tphd-pick").start();
    }
}
