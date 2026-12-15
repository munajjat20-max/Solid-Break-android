//! Android file picker (Storage Access Framework) for SolidCraft's Open and Save.
//! SolidCraft only sees local paths; SolidBreakActivity copies them from and to the picked document.

use std::sync::{Mutex, PoisonError};
use std::task::Poll;

use android_activity::AndroidApp;
use jni::objects::{JObject, JString, JValue};
use jni::{JNIEnv, JavaVM};
use solidcraft_ui_egui::ui_kit::{self, Action, Confirm, Text};
use solidcraft_ui_egui::{FilePickerFuture, Services};

/// The picker's answer until the UI takes it. One slot is enough: SolidCraft opens one picker at a time.
static PICKED: Mutex<Option<Option<String>>> = Mutex::new(None);

fn answer(path: Option<String>) {
    *PICKED.lock().unwrap_or_else(PoisonError::into_inner) = Some(path);
}

pub fn install(services: &mut Services, app: &AndroidApp) {
    let open_app = app.clone();
    services.pick_open = Some(Box::new(move |_| {
        pick(&open_app, |env, activity| {
            env.call_method(activity, "openFile", "()V", &[])?;
            Ok(())
        })
    }));
    let save_app = app.clone();
    services.pick_save = Some(Box::new(move |name, extensions| {
        pick(&save_app, |env, activity| {
            let name = env.new_string(name)?;
            let extensions = env.new_string(extensions.join(","))?;
            env.call_method(
                activity,
                "saveFile",
                "(Ljava/lang/String;Ljava/lang/String;)V",
                &[JValue::Object(&name), JValue::Object(&extensions)],
            )?;
            Ok(())
        })
    }));
}

/// Run `call` on SolidBreakActivity.
fn with_activity<T>(
    app: &AndroidApp,
    call: impl FnOnce(&mut JNIEnv, &JObject) -> jni::errors::Result<T>,
) -> jni::errors::Result<T> {
    // SAFETY: android-activity keeps both pointers valid for the life of the app.
    let vm = unsafe { JavaVM::from_raw(app.vm_as_ptr().cast()) }?;
    let activity = unsafe { JObject::from_raw(app.activity_as_ptr().cast()) };
    let mut env = vm.attach_current_thread()?;
    let result = call(&mut env, &activity);
    if result.is_err() {
        let _ = env.exception_clear();
    }
    result
}

/// Whether to ask for a save folder: none is chosen, or Android withdrew the access.
pub fn needs_save_folder(app: &AndroidApp) -> bool {
    with_activity(app, |env, activity| env.call_method(activity, "hasSaveFolder", "()Z", &[])?.z())
        .map(|has| !has)
        .unwrap_or_else(|err| {
            log::error!("could not read the save folder: {err}");
            false
        })
}

/// SolidCraft's own confirm dialog, shown while `open`. Android's folder screen follows it.
pub fn folder_prompt(ctx: &egui::Context, app: &AndroidApp, open: &mut bool) {
    if !*open {
        return;
    }
    let (closed, action) = Confirm::new(egui::Id::unique("sb_save_folder"), "save", "Choose a save folder")
        .actions("Choose folder", "Not now", None)
        .show(ctx, true, |ui| {
            ui_kit::text(
                ui,
                "Pick or create a folder for your designs, then tap Allow. This lets Solid Break read and write files there.",
                Text::Report("sb_save_folder", false),
            );
        });
    if action == Action::Ok {
        *open = false;
        let asked = with_activity(app, |env, activity| {
            env.call_method(activity, "chooseSaveFolder", "()V", &[])?;
            Ok(())
        });
        if let Err(err) = asked {
            log::error!("could not open the folder picker: {err}");
        }
    } else if closed || action == Action::Cancel {
        *open = false;
    }
}

fn pick(
    app: &AndroidApp,
    call: impl FnOnce(&mut JNIEnv, &JObject) -> jni::errors::Result<()>,
) -> FilePickerFuture {
    PICKED.lock().unwrap_or_else(PoisonError::into_inner).take();
    if let Err(err) = with_activity(app, call) {
        log::error!("could not open the Android file picker: {err}");
        answer(None);
    }
    // No waker: SolidCraft repaints and polls again while a picker is pending.
    Box::pin(std::future::poll_fn(|_| {
        match PICKED.lock().unwrap_or_else(PoisonError::into_inner).take() {
            Some(path) => Poll::Ready(path),
            None => Poll::Pending,
        }
    }))
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_wannazif_solidbreak_SolidBreakActivity_nativeOnPicked(
    mut env: JNIEnv,
    _this: JObject,
    path: JString,
) {
    let path = if path.is_null() {
        None
    } else {
        env.get_string(&path).ok().map(String::from)
    };
    answer(path);
}
