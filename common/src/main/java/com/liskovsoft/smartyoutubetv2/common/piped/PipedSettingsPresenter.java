package com.liskovsoft.smartyoutubetv2.common.piped;

import android.content.Context;

import com.liskovsoft.sharedutils.helpers.MessageHelpers;
import com.liskovsoft.smartyoutubetv2.common.R;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.ui.UiOptionItem;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.AppDialogPresenter;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.base.BasePresenter;
import com.liskovsoft.smartyoutubetv2.common.utils.SimpleEditDialog;

/**
 * Settings / Piped sync: server, login, enable switch, sync now, status.
 */
public class PipedSettingsPresenter extends BasePresenter<Void> {
    private final PipedSync mSync;

    private PipedSettingsPresenter(Context context) {
        super(context);
        mSync = PipedSync.instance(context);
    }

    public static PipedSettingsPresenter instance(Context context) {
        return new PipedSettingsPresenter(context);
    }

    public void show() {
        AppDialogPresenter dialog = AppDialogPresenter.instance(getContext());

        dialog.appendSingleSwitch(UiOptionItem.from(getContext().getString(R.string.piped_enable),
                option -> mSync.setEnabled(option.isSelected()),
                mSync.isEnabled()));

        if (mSync.isLoggedIn()) {
            dialog.appendSingleButton(UiOptionItem.from(getContext().getString(R.string.piped_sync_now), option -> {
                MessageHelpers.showMessage(getContext(), R.string.piped_syncing);
                mSync.syncNow(this::showResult);
            }));
            dialog.appendSingleButton(UiOptionItem.from(
                    getContext().getString(R.string.piped_logout, mSync.getUsername(), mSync.getApiUrl()), option -> {
                        mSync.logout();
                        dialog.closeDialog();
                        show();
                    }));
        } else {
            dialog.appendSingleButton(UiOptionItem.from(getContext().getString(R.string.piped_login), option -> {
                dialog.closeDialog();
                askServer();
            }));
        }

        dialog.appendSingleButton(UiOptionItem.from(mSync.getStatus(), option -> { }));

        dialog.showDialog(getContext().getString(R.string.piped_sync_title));
    }

    private void askServer() {
        String current = mSync.getApiUrl();
        SimpleEditDialog.show(getContext(),
                getContext().getString(R.string.piped_server),
                getContext().getString(R.string.piped_server_hint),
                current != null ? current : "https://",
                apiUrl -> {
                    askUsername(apiUrl);
                    return true;
                });
    }

    private void askUsername(String apiUrl) {
        String current = mSync.getUsername();
        SimpleEditDialog.show(getContext(),
                getContext().getString(R.string.piped_username),
                current != null ? current : "",
                username -> {
                    askPassword(apiUrl, username.trim());
                    return true;
                });
    }

    private void askPassword(String apiUrl, String username) {
        SimpleEditDialog.showPassword(getContext(),
                getContext().getString(R.string.piped_password),
                "",
                password -> {
                    MessageHelpers.showMessage(getContext(), R.string.piped_syncing);
                    mSync.login(apiUrl, username, password, message -> {
                        showResult(message);
                        show();
                    });
                    return true;
                });
    }

    private void showResult(String message) {
        MessageHelpers.showLongMessage(getContext(), message);
    }
}
