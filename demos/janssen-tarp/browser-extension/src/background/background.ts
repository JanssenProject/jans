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

// Start the background context even if the browser did not retain any alarms.
chrome.runtime.onStartup.addListener(() => void processDueTraceFetches(true));

// A service worker can restart independently of browser startup.
void processDueTraceFetches(true);
