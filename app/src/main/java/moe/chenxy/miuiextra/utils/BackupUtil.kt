package moe.chenxy.miuiextra.utils

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.widget.Toast
import moe.chenxy.miuiextra.R
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.FileOutputStream
import java.io.InputStreamReader

object BackupUtil {
    const val PREF_MAIN_SETTINGS = "chen_main_settings"
    const val PREF_VIB_EFFECT = "chen_vibrator_effect_settings"
    const val PREF_VIB = "chen_vibrator_settings"
    const val PREF_WALLPAPER_ZOOM = "chen_wallpaper_zoom_settings"

    val allPrefName = mutableListOf<String>(PREF_MAIN_SETTINGS, PREF_VIB_EFFECT, PREF_VIB, PREF_WALLPAPER_ZOOM)


    @SuppressLint("WorldReadableFiles")
    fun createJsonByPref(name: String, context: Context) : JSONObject {
        val ret = JSONObject()
        val content: JSONObject
        val pref = context.getSharedPreferences(name, Context.MODE_PRIVATE)

        ret.put("name", name)
        content = JSONObject(pref.all)
        ret.put("content", content)

        return ret
    }

    fun triggerBackupFile(uri: Uri, context: Context) {
        val rootArray = JSONArray()
        for (name in allPrefName) {
            rootArray.put(createJsonByPref(name, context))
        }
        context.contentResolver.openFileDescriptor(uri, "w")?.use {
            FileOutputStream(it.fileDescriptor).use {
                it.write(rootArray.toString().toByteArray())
            }
        }
    }

    @SuppressLint("WorldReadableFiles")
    fun triggerRestoreFile(uri: Uri, context: Context, perfNames: List<String>) {
        // Read json first
        val stringBuilder = StringBuilder()
        context.contentResolver.openInputStream(uri)?.use { inputStream ->
            BufferedReader(InputStreamReader(inputStream)).use { reader ->
                var line: String? = reader.readLine()
                while (line != null) {
                    stringBuilder.append(line)
                    line = reader.readLine()
                }
            }
        }

        val jsonArray = JSONArray(stringBuilder.toString())

        for (pName in perfNames) {
            var jsonObj: JSONObject? = null
            for (i in 0..jsonArray.length() - 1) {
                jsonObj = jsonArray.get(i) as JSONObject
                // max O(n2), but works. n max is 4
                if (jsonObj.get("name") == pName) break
            }
            if (jsonObj == null) {
                Toast.makeText(context, R.string.restore_failed, Toast.LENGTH_LONG).show()
                return
            }

            val prefEditor = context.getSharedPreferences(pName, Context.MODE_PRIVATE).edit()
            val content = jsonObj.getJSONObject("content")
            val keys = content.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                var value = content.get(key)

                when (value) {
                    is String -> {
                        if (value.contains("[") && value.contains("]")) {
                            value = value.replace("[", "").replace("]", "").replace(" ", "")
                            val array = value.split(",")
                            val stringSet = array.toSet()
                            prefEditor.putStringSet(key, stringSet)
                        } else {
                            prefEditor.putString(key, value)
                        }
                    }
                    is JSONArray -> {
                        val set = mutableSetOf<String>()
                        for (i in 0..value.length() - 1) {
                            set.add(value.getString(i))
                        }
                        prefEditor.putStringSet(key, set)
                    }
                    is Boolean -> prefEditor.putBoolean(key, value)
                    is Int -> prefEditor.putInt(key, value)
                }
            }
            prefEditor.apply()
            // 恢复完成后实时广播，通知注入进程更新内存态配置
            PrefsLiveSync.notifyChanged(context, pName)
        }
        Toast.makeText(context, R.string.restore_success, Toast.LENGTH_SHORT).show()
    }
}