package com.paos.alarm.agent

import com.paos.alarm.data.AlarmRecord
import com.paos.alarm.data.AlarmSpec
import com.paos.alarm.data.WriteRequest

/** The agent may edit alarms, but has no access to ringing sessions or their controls. */
interface AlarmStore {
    val instanceGeneration: String
    suspend fun get(id: String): AlarmRecord?
    suspend fun list(limit: Int, offset: Int): List<AlarmRecord>
    suspend fun next(): AlarmRecord?
    suspend fun replay(request: WriteRequest): AlarmRecord?
    suspend fun create(spec: AlarmSpec, request: WriteRequest? = null): AlarmRecord
    suspend fun update(id: String, revision: Long, spec: AlarmSpec, request: WriteRequest? = null): AlarmRecord
    suspend fun setEnabled(id: String, revision: Long, enabled: Boolean, request: WriteRequest? = null): AlarmRecord
    suspend fun delete(id: String, revision: Long, request: WriteRequest? = null): AlarmRecord
}
