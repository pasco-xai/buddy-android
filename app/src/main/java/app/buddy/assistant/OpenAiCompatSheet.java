package app.buddy.assistant;

import android.app.Activity;
import android.app.Dialog;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

import static app.buddy.assistant.Ui.*;

/**
 * Interactive bottom sheet to configure, test, select, or delete custom OpenAI-compatible endpoints
 * (Label, Base URL, API Key, Model ID) with quick presets and optional /models discovery.
 */
final class OpenAiCompatSheet {
    interface Saved {
        void onSaved(OpenAiCompatClient.Endpoint endpoint);
    }

    private OpenAiCompatSheet() {
    }

    static void show(Activity a, Saved after) {
        OpenAiCompatClient.Endpoint current = OpenAiCompatClient.active(a);
        show(a, current, after);
    }

    static void show(Activity a, OpenAiCompatClient.Endpoint editing, Saved after) {
        final Dialog[] dlg = new Dialog[1];
        final OpenAiCompatClient.Endpoint[] target = {editing};
        final boolean isNew = editing == null;

        LinearLayout c = column(a);
        c.addView(title(a, a.getString(R.string.openai_compat_sheet_title), 18));

        // Saved endpoints switcher (plus "+ New")
        List<OpenAiCompatClient.Endpoint> existing = OpenAiCompatClient.all(a);
        if (!existing.isEmpty()) {
            c.addView(sectionLabel(a, a.getString(R.string.openai_compat_saved_label)), gap(a, 10));
            Ui.Flow savedFlow = new Ui.Flow(a, 8);
            for (OpenAiCompatClient.Endpoint ep : existing) {
                boolean selected = target[0] != null && ep.id.equals(target[0].id);
                TextView chip = text(a, ep.name + " · " + ep.model, 13, selected ? ACCENT_TEXT : TEXT);
                chip.setTypeface(sans(a, selected ? 600 : 500));
                chip.setPaddingRelative(dp(a, 12), dp(a, 7), dp(a, 12), dp(a, 7));
                chip.setBackground(outlined(a, selected ? ACCENT_SOFT : BG, 12, selected ? ACCENT : OUTLINE, selected ? 2 : 1));
                chip.setOnClickListener(v -> {
                    OpenAiCompatClient.setActive(a, ep.id);
                    if (dlg[0] != null) dlg[0].dismiss();
                    show(a, ep, after);
                });
                savedFlow.addView(chip);
            }
            TextView addChip = text(a, a.getString(R.string.openai_compat_new), 13, isNew ? ACCENT_TEXT : MUTED);
            addChip.setTypeface(sans(a, 600));
            addChip.setPaddingRelative(dp(a, 12), dp(a, 7), dp(a, 12), dp(a, 7));
            addChip.setBackground(outlined(a, isNew ? ACCENT_SOFT : 0x00000000, 12, isNew ? ACCENT : OUTLINE, isNew ? 2 : 1));
            addChip.setOnClickListener(v -> {
                if (dlg[0] != null) dlg[0].dismiss();
                show(a, null, after);
            });
            savedFlow.addView(addChip);
            c.addView(savedFlow, gap(a, 6));
        }

        EditText nameEt = field(a, a.getString(R.string.openai_compat_name_hint), false);
        EditText baseUrlEt = field(a, a.getString(R.string.openai_compat_baseurl_hint), false);
        EditText apiKeyEt = field(a, "", true);
        EditText modelEt = field(a, a.getString(R.string.openai_compat_model_hint), false);

        if (isNew) {
            c.addView(text(a, a.getString(R.string.openai_compat_preset_label), 13, MUTED), gap(a, 12));
            LinearLayout presetMenu = row(a);
            presetMenu.setGravity(Gravity.CENTER_VERTICAL);
            presetMenu.setPaddingRelative(dp(a, 12), dp(a, 11), dp(a, 10), dp(a, 11));
            presetMenu.setBackground(outlined(a, BG, 12, OUTLINE, 1));
            TextView chosen = text(a, OpenAiCompatClient.PRESETS[0][0], 15, TEXT);
            presetMenu.addView(chosen, weight1());
            presetMenu.addView(icon(a, R.drawable.ms_expand_more, MUTED, 22));
            presetMenu.setOnClickListener(v -> {
                android.widget.PopupMenu pm = new android.widget.PopupMenu(
                        new android.view.ContextThemeWrapper(a, android.R.style.Theme_DeviceDefault_DayNight), presetMenu);
                for (String[] pr : OpenAiCompatClient.PRESETS) pm.getMenu().add(pr[0]);
                pm.setOnMenuItemClickListener(item -> {
                    String title = String.valueOf(item.getTitle());
                    chosen.setText(title);
                    for (String[] pr : OpenAiCompatClient.PRESETS) {
                        if (pr[0].equals(title)) {
                            nameEt.setText("Custom".equals(pr[0]) ? "" : pr[0]);
                            baseUrlEt.setText(pr[1]);
                            modelEt.setText(pr[2]);
                            break;
                        }
                    }
                    return true;
                });
                pm.show();
            });
            c.addView(presetMenu, gap(a, 6));
        } else {
            nameEt.setText(editing.name);
            baseUrlEt.setText(editing.baseUrl);
            modelEt.setText(editing.model);
        }

        Runnable updateKeyHint = () -> {
            String u = baseUrlEt.getText().toString().trim();
            boolean local = !u.isEmpty() && Providers.isLocal(u);
            if (!isNew) {
                String savedKey = OpenAiCompatClient.getKey(a, editing.id);
                apiKeyEt.setHint(a.getString(savedKey.isEmpty() ? R.string.openai_compat_apikey_hint
                        : R.string.openai_compat_apikey_keep_hint));
            } else {
                apiKeyEt.setHint(a.getString(local ? R.string.api_keys_key_optional_hint : R.string.openai_compat_apikey_hint));
            }
        };
        updateKeyHint.run();
        baseUrlEt.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int afterCount) {
            }

            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            public void afterTextChanged(android.text.Editable s) {
                updateKeyHint.run();
            }
        });

        c.addView(text(a, a.getString(R.string.openai_compat_name_hint), 12, MUTED), gap(a, 12));
        c.addView(nameEt, gap(a, 4));
        c.addView(text(a, a.getString(R.string.openai_compat_baseurl_label), 12, MUTED), gap(a, 10));
        c.addView(baseUrlEt, gap(a, 4));
        c.addView(text(a, a.getString(R.string.openai_compat_apikey_label), 12, MUTED), gap(a, 10));
        c.addView(apiKeyEt, gap(a, 4));

        LinearLayout modelHead = row(a);
        modelHead.setGravity(Gravity.CENTER_VERTICAL);
        modelHead.addView(text(a, a.getString(R.string.openai_compat_model_label), 12, MUTED), weight1());
        TextView fetchBtn = text(a, a.getString(R.string.openai_compat_fetch_models), 13, ACCENT_TEXT);
        fetchBtn.setTypeface(sans(a, 600));
        fetchBtn.setPaddingRelative(dp(a, 8), dp(a, 4), 0, dp(a, 4));
        modelHead.addView(fetchBtn);
        c.addView(modelHead, gap(a, 10));
        c.addView(modelEt, gap(a, 4));

        final List<String> discoveredModels = new ArrayList<>();
        if (!isNew) discoveredModels.addAll(editing.fetchedModels);
        Ui.Flow modelsFlow = new Ui.Flow(a, 6);
        modelsFlow.setVisibility(discoveredModels.isEmpty() ? View.GONE : View.VISIBLE);
        c.addView(modelsFlow, gap(a, 8));

        Runnable renderDiscovered = () -> {
            modelsFlow.removeAllViews();
            if (discoveredModels.isEmpty()) {
                modelsFlow.setVisibility(View.GONE);
                return;
            }
            modelsFlow.setVisibility(View.VISIBLE);
            int limit = Math.min(24, discoveredModels.size());
            for (int i = 0; i < limit; i++) {
                String id = discoveredModels.get(i);
                TextView chip = monoText(a, id, 12, TEXT);
                chip.setPaddingRelative(dp(a, 10), dp(a, 5), dp(a, 10), dp(a, 5));
                chip.setBackground(outlined(a, BG, 10, OUTLINE, 1));
                chip.setOnClickListener(v -> modelEt.setText(id));
                modelsFlow.addView(chip);
            }
        };
        renderDiscovered.run();

        TextView status = text(a, "", 13, MUTED);
        status.setVisibility(View.GONE);
        c.addView(status, gap(a, 8));

        fetchBtn.setOnClickListener(v -> {
            String base = baseUrlEt.getText().toString().trim();
            if (!OpenAiCompatClient.isUrlValid(base)) {
                Toast.makeText(a, R.string.openai_compat_need_url, Toast.LENGTH_SHORT).show();
                return;
            }
            String enteredKey = apiKeyEt.getText().toString().trim();
            String useKey = !enteredKey.isEmpty() ? enteredKey : isNew ? "" : OpenAiCompatClient.getKey(a, editing.id);
            fetchBtn.setEnabled(false);
            status.setVisibility(View.VISIBLE);
            status.setTextColor(MUTED);
            status.setText(R.string.openai_compat_fetching);
            OpenAiCompatClient.fetchModels(base, useKey, (models, err) -> {
                fetchBtn.setEnabled(true);
                if (err != null && !err.isEmpty()) {
                    status.setTextColor(ERR);
                    status.setText(err);
                    return;
                }
                discoveredModels.clear();
                discoveredModels.addAll(models);
                renderDiscovered.run();
                if (models.isEmpty()) {
                    status.setTextColor(MUTED);
                    status.setText(R.string.openai_compat_models_empty);
                } else {
                    status.setTextColor(OK);
                    status.setText(a.getString(R.string.openai_compat_models_found, models.size()));
                    if (modelEt.getText().toString().trim().isEmpty()) modelEt.setText(models.get(0));
                }
            });
        });

        Button save = button(a, a.getString(R.string.openai_compat_save), true);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(a, 52));
        sp.topMargin = dp(a, 14);
        c.addView(save, sp);

        Button test = button(a, a.getString(R.string.openai_compat_test), false);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(a, 48));
        tp.topMargin = dp(a, 8);
        c.addView(test, tp);

        test.setOnClickListener(v -> {
            String base = baseUrlEt.getText().toString().trim();
            String mod = modelEt.getText().toString().trim();
            String enteredKey = apiKeyEt.getText().toString().trim();
            String useKey = !enteredKey.isEmpty() ? enteredKey : isNew ? "" : OpenAiCompatClient.getKey(a, editing.id);
            if (!OpenAiCompatClient.isUrlValid(base)) {
                Toast.makeText(a, R.string.openai_compat_need_url, Toast.LENGTH_SHORT).show();
                return;
            }
            if (useKey.isEmpty() && OpenAiCompatClient.needsKeyForUrl(base)) {
                Toast.makeText(a, R.string.openai_compat_need_key, Toast.LENGTH_SHORT).show();
                return;
            }
            if (mod.isEmpty()) {
                Toast.makeText(a, R.string.openai_compat_need_model, Toast.LENGTH_SHORT).show();
                return;
            }
            test.setEnabled(false);
            status.setVisibility(View.VISIBLE);
            status.setTextColor(MUTED);
            status.setText(R.string.openai_compat_testing);
            OpenAiCompatClient.testConnection(base, useKey, mod, (ok, msg) -> {
                test.setEnabled(true);
                status.setTextColor(ok ? OK : ERR);
                status.setText(ok ? a.getString(R.string.openai_compat_test_ok, OpenAiCompatClient.hostLabel(base), msg) : msg);
            });
        });

        save.setOnClickListener(v -> {
            String nm = nameEt.getText().toString().trim();
            String base = OpenAiCompatClient.normalizeBaseUrl(baseUrlEt.getText().toString());
            String mod = modelEt.getText().toString().trim();
            String enteredKey = apiKeyEt.getText().toString().trim();
            String existingKey = isNew ? "" : OpenAiCompatClient.getKey(a, editing.id);
            String finalKey = !enteredKey.isEmpty() ? enteredKey : existingKey;

            if (!OpenAiCompatClient.isUrlValid(base)) {
                baseUrlEt.requestFocus();
                Toast.makeText(a, R.string.openai_compat_need_url, Toast.LENGTH_SHORT).show();
                return;
            }
            if (finalKey.isEmpty() && OpenAiCompatClient.needsKeyForUrl(base)) {
                apiKeyEt.requestFocus();
                Toast.makeText(a, R.string.openai_compat_need_key, Toast.LENGTH_SHORT).show();
                return;
            }
            if (mod.isEmpty()) {
                modelEt.requestFocus();
                Toast.makeText(a, R.string.openai_compat_need_model, Toast.LENGTH_SHORT).show();
                return;
            }

            if (nm.isEmpty()) nm = OpenAiCompatClient.hostLabel(base);
            OpenAiCompatClient.Endpoint ep = isNew
                    ? new OpenAiCompatClient.Endpoint(OpenAiCompatClient.newId(a, nm), nm, base, mod)
                    : new OpenAiCompatClient.Endpoint(editing.id, nm, base, mod);
            ep.fetchedModels.clear();
            if (!ep.fetchedModels.contains(mod)) ep.fetchedModels.add(mod);
            for (String m : discoveredModels) {
                if (!m.isEmpty() && !ep.fetchedModels.contains(m)) ep.fetchedModels.add(m);
            }
            try {
                OpenAiCompatClient.save(a, ep, !enteredKey.isEmpty() ? enteredKey : isNew ? "" : null, true);
                ChatHub.get(a).changed();
                if (dlg[0] != null) dlg[0].dismiss();
                if (after != null) after.onSaved(ep);
            } catch (Exception e) {
                status.setVisibility(View.VISIBLE);
                status.setTextColor(ERR);
                status.setText(e.getMessage());
            }
        });

        if (!isNew) {
            TextView del = text(a, a.getString(R.string.openai_compat_delete), 14, ERR);
            del.setGravity(Gravity.CENTER);
            del.setPaddingRelative(0, dp(a, 14), 0, dp(a, 6));
            del.setOnClickListener(v -> {
                OpenAiCompatClient.remove(a, editing.id);
                ChatHub.get(a).changed();
                if (dlg[0] != null) dlg[0].dismiss();
                if (after != null) after.onSaved(OpenAiCompatClient.active(a));
            });
            c.addView(del, full());
        }

        dlg[0] = bottomSheet(a, protect(c));
        dlg[0].show();
    }

    private static EditText field(Activity a, String hint, boolean secret) {
        EditText et = new EditText(a);
        Ui.caret(et);
        et.setHint(hint);
        et.setHintTextColor(MUTED);
        et.setTextColor(TEXT);
        et.setTypeface(mono(a, 400));
        et.setTextSize(14);
        et.setSingleLine(true);
        et.setInputType(secret ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        if (secret) et.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        et.setPaddingRelative(dp(a, 12), dp(a, 12), dp(a, 12), dp(a, 12));
        et.setBackground(outlined(a, BG, 12, OUTLINE, 1));
        return et;
    }

    private static LinearLayout.LayoutParams gap(Activity a, int top) {
        LinearLayout.LayoutParams p = full();
        p.topMargin = dp(a, top);
        return p;
    }
}
