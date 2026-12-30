use std::sync::{Arc, Mutex, OnceLock};

use jni::objects::{GlobalRef, JObject, JString, JValue};
use jni::JavaVM;
use operit_host_api::{
    HostError, HostResult, LocalInferenceHost, LocalSttInferenceHostRequest,
    LocalSttInferenceHostResponse, LocalTtsInferenceHostRequest, LocalTtsInferenceHostResponse,
};
use serde::de::DeserializeOwned;
use serde::Serialize;

use crate::secret_store::androidHostSecretStoreBridge;

struct AndroidLocalSpeechBridge {
    vm: JavaVM,
    host: GlobalRef,
}

fn androidLocalSpeechBridgeSlot() -> &'static Mutex<Option<Arc<AndroidLocalSpeechBridge>>> {
    static BRIDGE: OnceLock<Mutex<Option<Arc<AndroidLocalSpeechBridge>>>> = OnceLock::new();
    BRIDGE.get_or_init(|| Mutex::new(None))
}

/// Registers an in-process Java local speech host (used by the privileged module app_process).
pub fn setAndroidLocalSpeechBridge(vm: JavaVM, host: GlobalRef) -> HostResult<()> {
    let mut guard = androidLocalSpeechBridgeSlot()
        .lock()
        .map_err(|_| HostError::new("Android local speech bridge lock is poisoned"))?;
    *guard = Some(Arc::new(AndroidLocalSpeechBridge { vm, host }));
    Ok(())
}

/// Clears the privileged in-process Java local speech host when the module Core stops.
pub fn clearAndroidLocalSpeechBridge() {
    if let Ok(mut guard) = androidLocalSpeechBridgeSlot().lock() {
        *guard = None;
    }
}

fn androidLocalSpeechBridge() -> HostResult<Option<Arc<AndroidLocalSpeechBridge>>> {
    let guard = androidLocalSpeechBridgeSlot()
        .lock()
        .map_err(|_| HostError::new("Android local speech bridge lock is poisoned"))?;
    Ok(guard.clone())
}

#[derive(Clone, Default)]
pub struct AndroidLocalInferenceHost;

impl AndroidLocalInferenceHost {
    /// Creates an Android local inference host backed by the registered Java runtime host.
    pub fn new() -> Self {
        Self
    }
}

#[operit_host_api::async_trait]
impl LocalInferenceHost for AndroidLocalInferenceHost {
    /// Transcribes one local audio request through the Android Sherpa ONNX host.
    async fn transcribeLocalSpeech(
        &self,
        request: LocalSttInferenceHostRequest,
    ) -> HostResult<LocalSttInferenceHostResponse> {
        callLocalInferenceHost("transcribeLocalSpeech", &request)
    }

    /// Synthesizes one local speech request through the Android Sherpa ONNX host.
    async fn synthesizeLocalSpeech(
        &self,
        request: LocalTtsInferenceHostRequest,
    ) -> HostResult<LocalTtsInferenceHostResponse> {
        callLocalInferenceHost("synthesizeLocalSpeech", &request)
    }
}

/// Formats and clears any pending Java exception raised by the local speech host.
fn jniLocalInferenceError(
    env: &mut jni::JNIEnv<'_>,
    methodName: &str,
    error: jni::errors::Error,
) -> HostError {
    let exception = env.exception_occurred().ok();
    let _ = env.exception_clear();
    let detail = exception.filter(|ex| !ex.is_null()).and_then(|ex| {
        let message = env
            .call_method(ex, "toString", "()Ljava/lang/String;", &[])
            .ok()?
            .l()
            .ok()?;
        let message = JString::from(message);
        env.get_string(&message).ok().map(String::from)
    });
    let _ = env.exception_clear();
    HostError::new(format!(
        "Android local inference method {methodName} failed: {}",
        detail.unwrap_or_else(|| error.to_string())
    ))
}

/// Calls one JSON local inference method on the registered Java runtime host.
#[allow(non_snake_case)]
fn callLocalInferenceHost<Request, Response>(
    methodName: &str,
    request: &Request,
) -> HostResult<Response>
where
    Request: Serialize,
    Response: DeserializeOwned,
{
    let requestJson = serde_json::to_string(request).map_err(|error| {
        HostError::new(format!(
            "Android local inference request serialization failed: {error}"
        ))
    })?;
    let (vm_holder_speech, vm_holder_app) = match androidLocalSpeechBridge()? {
        Some(bridge) => (Some(bridge), None),
        None => (None, Some(androidHostSecretStoreBridge()?)),
    };
    let (vm, host_obj) = if let Some(ref bridge) = vm_holder_speech {
        (&bridge.vm, bridge.host.as_obj())
    } else {
        let bridge = vm_holder_app.as_ref().expect("app bridge must be present");
        (&bridge.vm, bridge.host.as_obj())
    };
    let mut env = crate::attachCurrentThread(vm).map_err(|error| {
        HostError::new(format!(
            "Android local inference thread attachment failed: {error}"
        ))
    })?;
    let requestString = env.new_string(requestJson).map_err(|error| {
        HostError::new(format!(
            "Android local inference request allocation failed: {error}"
        ))
    })?;
    let requestObject = JObject::from(requestString);
    let responseObject = env
        .call_method(
            host_obj,
            methodName,
            "(Ljava/lang/String;)Ljava/lang/String;",
            &[JValue::Object(&requestObject)],
        )
        .map_err(|error| jniLocalInferenceError(&mut env, methodName, error))?
        .l()
        .map_err(|error| {
            HostError::new(format!(
                "Android local inference method {methodName} returned an invalid object: {error}"
            ))
        })?;
    if responseObject.is_null() {
        return Err(HostError::new(format!(
            "Android local inference method {methodName} returned null"
        )));
    }
    let responseString = JString::from(responseObject);
    let responseJson: String = env
        .get_string(&responseString)
        .map_err(|error| {
            HostError::new(format!(
                "Android local inference response decoding failed: {error}"
            ))
        })?
        .into();
    serde_json::from_str::<Response>(&responseJson).map_err(|error| {
        HostError::new(format!(
            "Android local inference response JSON is invalid: {error}"
        ))
    })
}
