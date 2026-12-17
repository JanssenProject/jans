import { isTraceFetchAlarm, processDueTraceFetches } from '../features/cedarling/services/traceEvidenceService';

chrome.runtime.onMessage.addListener((msg, sender, sendResponse) => {
    console.log(msg);
    console.log(sender);
    sendResponse("Front the background Script");
})

chrome.alarms?.onAlarm.addListener((alarm) => {
    if (isTraceFetchAlarm(alarm.name)) {
        void processDueTraceFetches();
    }
});

// A service worker can restart independently of browser startup.
void processDueTraceFetches(true);
