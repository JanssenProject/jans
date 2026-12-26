---
tags:
- administration
- reference
- json
- properties
---

# Lock Configuration Properties

| Property Name | Description |  | 
|-----|-----|-----|
| allowedProducerIds | Producer ids the client is allowed to submit records for; "*" allows any producer | [Details](#allowedproducerids) |
| auditPersistenceMode | Audit persistence mode | [Details](#auditpersistencemode) |
| baseDN | Entry Base distinguished name (DN) that identifies the starting point of a search | [Details](#basedn) |
| baseEndpoint | Lock base endpoint URL | [Details](#baseendpoint) |
| batchIngestEnabled | Write a bulk request, and a single submission, with one atomic database transaction when the store supports it; otherwise, or when disabled, each element is ingested one by one with about three commits per record | [Details](#batchingestenabled) |
| batchVerifyThreads | Threads that verify the elements of one batch in parallel when batchIngestEnabled is true; 0 verifies them one after another in the request thread; clamped to 64 | [Details](#batchverifythreads) |
| cedarlingConfiguration | Cedarling configuration | [Details](#cedarlingconfiguration) |
| chainRegistrationMode | How producer chains come to exist: PRE_REGISTERED (admin API only) or FIRST_OBSERVED (a genesis record of an unregistered chain registers it); an unknown value is treated as PRE_REGISTERED | [Details](#chainregistrationmode) |
| cleanServiceBatchChunkSize | Each clean up iteration fetches chunk of expired data per base dn and removes it from storage | [Details](#cleanservicebatchchunksize) |
| cleanServiceInterval | Time interval for the Clean Service in seconds | [Details](#cleanserviceinterval) |
| clientDomainBindings | OAuth client to evidence-domain bindings | [Details](#clientdomainbindings) |
| clientId | OAuth client id bound to the evidence domain | [Details](#clientid) |
| clientId | Lock Client ID | [Details](#clientid) |
| clientPassword | Lock client password | [Details](#clientpassword) |
| correlationRetryLimit | Maximum retries when a correlation neighbor update hits a version conflict | [Details](#correlationretrylimit) |
| cryptoProvider | TRACE cryptography implementation: JAVA (BouncyCastle, in-process) or NATIVE (jans-trace-core through the jans-trace-java binding); an unknown value is treated as JAVA | [Details](#cryptoprovider) |
| defaultAllowedProducerIds | Producer ids a client without an explicit binding may submit records for in the default evidence domain; empty means none | [Details](#defaultallowedproducerids) |
| defaultEvidenceDomainId | Evidence domain id used when a submitting client has no explicit binding | [Details](#defaultevidencedomainid) |
| disableExternalLoggerConfiguration | Choose whether to disable external log4j configuration override | [Details](#disableexternalloggerconfiguration) |
| disableJdkLogger | Choose whether to disable JDK loggers | [Details](#disablejdklogger) |
| enabled | Enable TRACE evidence ingestion endpoints | [Details](#enabled) |
| errorReasonEnabled | Boolean value specifying whether to return detailed reason of the error from AS. Default value is false | [Details](#errorreasonenabled) |
| evidenceDomainId | Evidence domain id the client is bound to | [Details](#evidencedomainid) |
| evidenceRetentionDays | Days after receipt when evidence retention removes the stored assertion text and the derived token, index and policy keys of a record and keeps a tombstone with the record identity, execution pair, content digest and receipt data; 0 or less disables evidence retention and Lock keeps the content forever | [Details](#evidenceretentiondays) |
| evidenceRetentionTestSeconds | Test stands only: when above 0, replaces evidenceRetentionDays with this many seconds, never less than 60; Lock logs a warning at each retention run while it is set | [Details](#evidenceretentiontestseconds) |
| externalLoggerConfiguration | The path to the external log4j2 logging configuration | [Details](#externalloggerconfiguration) |
| grpcConfiguration | gRPC server configuration | [Details](#grpcconfiguration) |
| grpcPort | Specify grpc port | [Details](#grpcport) |
| investigationMaxPageSize | Maximum count accepted by the investigation endpoints, 1-1000 | [Details](#investigationmaxpagesize) |
| investigationSearchRetentionDays | Days back from now an investigation search returns index entries; older entries are not returned | [Details](#investigationsearchretentiondays) |
| latenessThresholdSeconds | Seconds after signed_at a record is accepted before being flagged late | [Details](#latenessthresholdseconds) |
| loggingLayout | Logging layout used for Jans Authorization Server loggers | [Details](#logginglayout) |
| loggingLevel | Specify the logging level of loggers | [Details](#logginglevel) |
| maxArrayLength | Maximum accepted JSON array length in a TRACE assertion | [Details](#maxarraylength) |
| maxBulkRecords | Maximum number of assertions accepted in one POST /audit/trace/bulk request | [Details](#maxbulkrecords) |
| maxBulkRequestBytes | Maximum total body size, in bytes, buffered for one POST /audit/trace/bulk request; clamped to 16777216 regardless of this value | [Details](#maxbulkrequestbytes) |
| maxFutureSkewSeconds | Seconds a signed_at may be ahead of Lock's clock before the record is rejected | [Details](#maxfutureskewseconds) |
| maxJsonDepth | Maximum accepted JSON nesting depth of a TRACE assertion | [Details](#maxjsondepth) |
| maxObjectMembers | Maximum accepted JSON object member count in a TRACE assertion | [Details](#maxobjectmembers) |
| maxRequestBytes | Maximum accepted TRACE request body size in bytes | [Details](#maxrequestbytes) |
| maxStringLength | Maximum accepted JSON string length (UTF-16 units) in a TRACE assertion | [Details](#maxstringlength) |
| messageConsumerType | PubSub consumer service | [Details](#messageconsumertype) |
| metricAggregationConfiguration | Metric aggregation settings. Builds HOURLY, DAILY, WEEKLY and MONTHLY rows in jansMetricAggregation from raw metric rows. Runs only when the metric reporter is enabled and metricAggregationConfiguration.enabled is true (default true). When the property is missing, all defaults apply | [Details](#metricaggregationconfiguration) |
| metricReporterEnabled | Enable metric reporter | [Details](#metricreporterenabled) |
| metricReporterInterval | The interval for metric reporter in seconds | [Details](#metricreporterinterval) |
| metricReporterKeepDataDays | The days to keep metric reported data | [Details](#metricreporterkeepdatadays) |
| openIdIssuer | OpenID issuer URL | [Details](#openidissuer) |
| pendingReceiptTimeoutSeconds | Seconds a PENDING receipt may stay unresolved before the repair timer settles it | [Details](#pendingreceipttimeoutseconds) |
| policyMismatchGraceSeconds | Seconds after the last Lock node stops serving a policy store release during which records judged under it are not flagged policy_mismatch_flag; the check uses the larger of this and latenessThresholdSeconds, plus about 130 seconds for update and cache lag | [Details](#policymismatchgraceseconds) |
| policyReleaseRetentionDays | Days a policy store release no node serves any more is kept for the policy release check before it is deleted; never less than the check's acceptance window | [Details](#policyreleaseretentiondays) |
| postCommitCorrelationThreads | Threads that update the derived flags of neighboring records after a batch commit when batchIngestEnabled is true, so the response normally does not wait for them, though a task runs in the request thread when the pool queue is full; 0 updates them in the request thread before the response; clamped to 64 | [Details](#postcommitcorrelationthreads) |
| protectionMode | Protection mode for the Lock server (OAuth or Cedarling) | [Details](#protectionmode) |
| rangeAllocationBackoffMs | Base in milliseconds of the jittered exponential backoff before a batch retries its receipt range after losing a position race; retry k waits a random time between 0 and min(base * 2^(k-1), rangeAllocationMaxBackoffMs) with the domain lock released; 0 disables the wait; a negative value means the default | [Details](#rangeallocationbackoffms) |
| rangeAllocationMaxBackoffMs | Cap in milliseconds of one backoff wait before a receipt range retry; 0 or less means the default | [Details](#rangeallocationmaxbackoffms) |
| rangeAllocationRetryLimit | Maximum attempts when reserving a contiguous receipt range for a batch (batchIngestEnabled is true) before the batch falls back to per-record ingest; 0 or less means the default | [Details](#rangeallocationretrylimit) |
| receiptAllocationRetryLimit | Maximum attempts when claiming one receipt-chain sequence number for a single record on the one-by-one path; the batch path uses rangeAllocationRetryLimit | [Details](#receiptallocationretrylimit) |
| receiptRepairIntervalSeconds | Interval in seconds between receipt repair timer runs | [Details](#receiptrepairintervalseconds) |
| restrictHumanIdentityForReadonly | When true, a caller whose token has trace.readonly but neither trace.investigate nor trace.admin receives, for a record that names a human_principal or human_sponsor, no assertion text and a pseudonymized sub in place of the person's sub; false returns the full record to every trace.readonly caller; the default is true | [Details](#restricthumanidentityforreadonly) |
| serverMode | gRPC server mode | [Details](#servermode) |
| statEnabled | Active stat enabled | [Details](#statenabled) |
| statTimerIntervalInSeconds | Statistical data capture time interval | [Details](#stattimerintervalinseconds) |
| tlsCertChainFilePath | TLS Cert Chain File Path | [Details](#tlscertchainfilepath) |
| tlsPrivateKeyFilePath | TLS Private Key File Path | [Details](#tlsprivatekeyfilepath) |
| tokenChannels | List of token channel names | [Details](#tokenchannels) |
| traceConfiguration | TRACE evidence ingestion configuration | [Details](#traceconfiguration) |
| useTls | Use TLS for gRPC communication | [Details](#usetls) |


## allowedProducerIds

- Description: Producer ids the client is allowed to submit records for; "*" allows any producer

- Required: No

- Default value: None


## auditPersistenceMode

- Description: Audit persistence mode

- Required: No

- Default value: None


## baseDN

- Description: Entry Base distinguished name (DN) that identifies the starting point of a search

- Required: No

- Default value: None


## baseEndpoint

- Description: Lock base endpoint URL

- Required: No

- Default value: None


## batchIngestEnabled

- Description: Write a bulk request, and a single submission, with one atomic database transaction when the store supports it; otherwise, or when disabled, each element is ingested one by one with about three commits per record

- Required: No

- Default value: false


## batchVerifyThreads

- Description: Threads that verify the elements of one batch in parallel when batchIngestEnabled is true; 0 verifies them one after another in the request thread; clamped to 64

- Required: No

- Default value: 0


## cedarlingConfiguration

- Description: Cedarling configuration

- Required: No

- Default value: None


## chainRegistrationMode

- Description: How producer chains come to exist: PRE_REGISTERED (admin API only) or FIRST_OBSERVED (a genesis record of an unregistered chain registers it); an unknown value is treated as PRE_REGISTERED

- Required: No

- Default value: PRE_REGISTERED


## cleanServiceBatchChunkSize

- Description: Each clean up iteration fetches chunk of expired data per base dn and removes it from storage

- Required: No

- Default value: None


## cleanServiceInterval

- Description: Time interval for the Clean Service in seconds

- Required: No

- Default value: None


## clientDomainBindings

- Description: OAuth client to evidence-domain bindings

- Required: No

- Default value: None


## clientId

- Description: OAuth client id bound to the evidence domain

- Required: No

- Default value: None


## clientId

- Description: Lock Client ID

- Required: No

- Default value: None


## clientPassword

- Description: Lock client password

- Required: No

- Default value: None


## correlationRetryLimit

- Description: Maximum retries when a correlation neighbor update hits a version conflict

- Required: No

- Default value: 3


## cryptoProvider

- Description: TRACE cryptography implementation: JAVA (BouncyCastle, in-process) or NATIVE (jans-trace-core through the jans-trace-java binding); an unknown value is treated as JAVA

- Required: No

- Default value: JAVA


## defaultAllowedProducerIds

- Description: Producer ids a client without an explicit binding may submit records for in the default evidence domain; empty means none

- Required: No

- Default value: None


## defaultEvidenceDomainId

- Description: Evidence domain id used when a submitting client has no explicit binding

- Required: No

- Default value: None


## disableExternalLoggerConfiguration

- Description: Choose whether to disable external log4j configuration override

- Required: No

- Default value: true


## disableJdkLogger

- Description: Choose whether to disable JDK loggers

- Required: No

- Default value: true


## enabled

- Description: Enable TRACE evidence ingestion endpoints

- Required: No

- Default value: true


## errorReasonEnabled

- Description: Boolean value specifying whether to return detailed reason of the error from AS. Default value is false

- Required: No

- Default value: false


## evidenceDomainId

- Description: Evidence domain id the client is bound to

- Required: No

- Default value: None


## evidenceRetentionDays

- Description: Days after receipt when evidence retention removes the stored assertion text and the derived token, index and policy keys of a record and keeps a tombstone with the record identity, execution pair, content digest and receipt data; 0 or less disables evidence retention and Lock keeps the content forever

- Required: No

- Default value: 0


## evidenceRetentionTestSeconds

- Description: Test stands only: when above 0, replaces evidenceRetentionDays with this many seconds, never less than 60; Lock logs a warning at each retention run while it is set

- Required: No

- Default value: 0


## externalLoggerConfiguration

- Description: The path to the external log4j2 logging configuration

- Required: No

- Default value: None


## grpcConfiguration

- Description: gRPC server configuration

- Required: No

- Default value: None


## grpcPort

- Description: Specify grpc port

- Required: No

- Default value: 50051


## investigationMaxPageSize

- Description: Maximum count accepted by the investigation endpoints, 1-1000

- Required: No

- Default value: 1000


## investigationSearchRetentionDays

- Description: Days back from now an investigation search returns index entries; older entries are not returned

- Required: No

- Default value: 90


## latenessThresholdSeconds

- Description: Seconds after signed_at a record is accepted before being flagged late

- Required: No

- Default value: 300


## loggingLayout

- Description: Logging layout used for Jans Authorization Server loggers

- Required: No

- Default value: None


## loggingLevel

- Description: Specify the logging level of loggers

- Required: No

- Default value: None


## maxArrayLength

- Description: Maximum accepted JSON array length in a TRACE assertion

- Required: No

- Default value: 256


## maxBulkRecords

- Description: Maximum number of assertions accepted in one POST /audit/trace/bulk request

- Required: No

- Default value: 100


## maxBulkRequestBytes

- Description: Maximum total body size, in bytes, buffered for one POST /audit/trace/bulk request; clamped to 16777216 regardless of this value

- Required: No

- Default value: 4194304


## maxFutureSkewSeconds

- Description: Seconds a signed_at may be ahead of Lock's clock before the record is rejected

- Required: No

- Default value: 300


## maxJsonDepth

- Description: Maximum accepted JSON nesting depth of a TRACE assertion

- Required: No

- Default value: 32


## maxObjectMembers

- Description: Maximum accepted JSON object member count in a TRACE assertion

- Required: No

- Default value: 256


## maxRequestBytes

- Description: Maximum accepted TRACE request body size in bytes

- Required: No

- Default value: 262144


## maxStringLength

- Description: Maximum accepted JSON string length (UTF-16 units) in a TRACE assertion

- Required: No

- Default value: 8192


## messageConsumerType

- Description: PubSub consumer service

- Required: No

- Default value: None


## metricAggregationConfiguration

- Description: Metric aggregation settings. Builds HOURLY, DAILY, WEEKLY and MONTHLY rows in jansMetricAggregation from raw metric rows. Runs only when the metric reporter is enabled and metricAggregationConfiguration.enabled is true (default true). When the property is missing, all defaults apply

- Required: No

- Default value: None


## metricReporterEnabled

- Description: Enable metric reporter

- Required: No

- Default value: None


## metricReporterInterval

- Description: The interval for metric reporter in seconds

- Required: No

- Default value: None


## metricReporterKeepDataDays

- Description: The days to keep metric reported data

- Required: No

- Default value: None


## openIdIssuer

- Description: OpenID issuer URL

- Required: No

- Default value: None


## pendingReceiptTimeoutSeconds

- Description: Seconds a PENDING receipt may stay unresolved before the repair timer settles it

- Required: No

- Default value: 120


## policyMismatchGraceSeconds

- Description: Seconds after the last Lock node stops serving a policy store release during which records judged under it are not flagged policy_mismatch_flag; the check uses the larger of this and latenessThresholdSeconds, plus about 130 seconds for update and cache lag

- Required: No

- Default value: 300


## policyReleaseRetentionDays

- Description: Days a policy store release no node serves any more is kept for the policy release check before it is deleted; never less than the check's acceptance window

- Required: No

- Default value: 30


## postCommitCorrelationThreads

- Description: Threads that update the derived flags of neighboring records after a batch commit when batchIngestEnabled is true, so the response normally does not wait for them, though a task runs in the request thread when the pool queue is full; 0 updates them in the request thread before the response; clamped to 64

- Required: No

- Default value: 0


## protectionMode

- Description: Protection mode for the Lock server (OAuth or Cedarling)

- Required: No

- Default value: None


## rangeAllocationBackoffMs

- Description: Base in milliseconds of the jittered exponential backoff before a batch retries its receipt range after losing a position race; retry k waits a random time between 0 and min(base * 2^(k-1), rangeAllocationMaxBackoffMs) with the domain lock released; 0 disables the wait; a negative value means the default

- Required: No

- Default value: 5


## rangeAllocationMaxBackoffMs

- Description: Cap in milliseconds of one backoff wait before a receipt range retry; 0 or less means the default

- Required: No

- Default value: 250


## rangeAllocationRetryLimit

- Description: Maximum attempts when reserving a contiguous receipt range for a batch (batchIngestEnabled is true) before the batch falls back to per-record ingest; 0 or less means the default

- Required: No

- Default value: 32


## receiptAllocationRetryLimit

- Description: Maximum attempts when claiming one receipt-chain sequence number for a single record on the one-by-one path; the batch path uses rangeAllocationRetryLimit

- Required: No

- Default value: 8


## receiptRepairIntervalSeconds

- Description: Interval in seconds between receipt repair timer runs

- Required: No

- Default value: 300


## restrictHumanIdentityForReadonly

- Description: When true, a caller whose token has trace.readonly but neither trace.investigate nor trace.admin receives, for a record that names a human_principal or human_sponsor, no assertion text and a pseudonymized sub in place of the person's sub; false returns the full record to every trace.readonly caller; the default is true

- Required: No

- Default value: true


## serverMode

- Description: gRPC server mode

- Required: No

- Default value: None


## statEnabled

- Description: Active stat enabled

- Required: No

- Default value: None


## statTimerIntervalInSeconds

- Description: Statistical data capture time interval

- Required: No

- Default value: None


## tlsCertChainFilePath

- Description: TLS Cert Chain File Path

- Required: No

- Default value: 


## tlsPrivateKeyFilePath

- Description: TLS Private Key File Path

- Required: No

- Default value: 


## tokenChannels

- Description: List of token channel names

- Required: No

- Default value: jans_token


## traceConfiguration

- Description: TRACE evidence ingestion configuration

- Required: No

- Default value: None


## useTls

- Description: Use TLS for gRPC communication

- Required: No

- Default value: false


