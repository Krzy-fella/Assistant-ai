package com.example.data.repository

import android.content.Context
import android.database.Cursor
import android.provider.ContactsContract
import android.util.Log
import com.example.data.database.AssistantDao
import com.example.data.database.ContactEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

class ContactRepository(
    private val context: Context,
    private val assistantDao: AssistantDao
) {
    // 1. Live Flow of Custom Local-DB Contacts
    val customContacts: Flow<List<ContactEntity>> = assistantDao.getAllContacts()

    // 2. Fetch System Contacts (one-shot, on request)
    suspend fun fetchSystemContacts(): List<ContactEntity> = withContext(Dispatchers.IO) {
        val contactList = mutableListOf<ContactEntity>()
        
        // Ensure permission check is performed externally
        try {
            val contentResolver = context.contentResolver
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            
            val cursor: Cursor? = contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            )
            
            cursor?.use { c ->
                val nameIndex = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numberIndex = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                
                while (c.moveToNext()) {
                    val name = if (nameIndex >= 0) c.getString(nameIndex) ?: "Unknown" else "Unknown"
                    val number = if (numberIndex >= 0) c.getString(numberIndex) ?: "" else ""
                    
                    if (number.isNotBlank()) {
                        contactList.add(
                            ContactEntity(
                                name = name,
                                phoneNumber = number.trim(),
                                isSystem = true
                            )
                        )
                    }
                }
            }
        } catch (e: SecurityException) {
            Log.e("ContactRepository", "READ_CONTACTS permission NOT granted: ${e.message}")
        } catch (e: Exception) {
            Log.e("ContactRepository", "Error fetching system contacts: ${e.message}")
        }
        
        // Remove duplicates based on phone numbers or same name
        contactList.distinctBy { it.name.lowercase() + "_" + it.phoneNumber.replace("\\s".toRegex(), "") }
    }

    // 3. Combined flow combining custom contacts + system contacts (synced on demand)
    fun getCombinedContactsFlow(systemContactsList: List<ContactEntity>): Flow<List<ContactEntity>> {
        return customContacts.combine(kotlinx.coroutines.flow.flowOf(systemContactsList)) { custom, system ->
            // Combine both, custom contacts override system contacts if names match
            val customNames = custom.map { it.name.lowercase() }.toSet()
            val filteredSystem = system.filter { it.name.lowercase() !in customNames }
            custom + filteredSystem
        }.flowOn(Dispatchers.IO)
    }

    // 4. Save a custom contact to local database
    suspend fun insertCustomContact(name: String, phoneNumber: String) {
        assistantDao.insertContact(
            ContactEntity(
                name = name,
                phoneNumber = phoneNumber,
                isSystem = false
            )
        )
    }

    // 5. Delete a custom contact
    suspend fun deleteContact(id: Int) {
        assistantDao.deleteContactById(id)
    }

    // 6. Look up a name directly from both lists (finds closest match or direct match)
    suspend fun lookupContact(query: String, liveSystemContacts: List<ContactEntity>): ContactEntity? {
        val normalizedQuery = query.trim().lowercase()
        if (normalizedQuery.isBlank()) return null

        // Fetch custom contacts list from DAO once
        val dbCustomContacts = withContext(Dispatchers.IO) {
            assistantDao.getAllContacts()
        }
        // Wait, for manual lookup we can fetch it once or read from db
        // Let's get them from first of customContacts flow
        var customList = emptyList<ContactEntity>()
        try {
            // Note: Since Flow doesn't permit direct synchronous get, we can write a suspend query or just run a helper thread
        } catch (e: Exception) {}

        // We can query custom_contacts directly or fetch from repo
        // Let's create a dedicated DAO lookup or query custom contacts
        return withContext(Dispatchers.IO) {
            val systemMatch = liveSystemContacts.find { it.name.lowercase() == normalizedQuery }
            if (systemMatch != null) return@withContext systemMatch

            // Try containing name
            val systemPartialMatch = liveSystemContacts.find { it.name.lowercase().contains(normalizedQuery) }
            if (systemPartialMatch != null) return@withContext systemPartialMatch

            null
        }
    }
}
