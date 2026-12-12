package com.rekanbridge.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Persistent SkillStore (PROTOCOL-V3.md §8.1): a JSON file in the app's
 * private storage (filesDir/skills.json). Skills for blocked apps are
 * rejected. Replay is run by ProgramEngine/StepRunner behind fingerprint
 * gates; replay results update success/fail/degraded/post_fp here.
 */
object SkillStore {

    private const val FILE_NAME = "skills.json"
    private const val TRAJECTORY_FILE = "last-trajectory.json"

    @Synchronized
    private fun loadAll(ctx: Context): JSONArray {
        val f = File(ctx.filesDir, FILE_NAME)
        if (!f.exists()) return JSONArray()
        return try {
            JSONArray(f.readText(Charsets.UTF_8))
        } catch (e: Exception) {
            JSONArray()
        }
    }

    @Synchronized
    private fun saveAll(ctx: Context, arr: JSONArray) {
        val f = File(ctx.filesDir, FILE_NAME)
        val tmp = File(ctx.filesDir, "$FILE_NAME.tmp")
        tmp.writeText(arr.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(f)) {
            f.writeText(arr.toString(), Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun findIndex(arr: JSONArray, idOrName: String): Int {
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            if (s.optString("id") == idOrName) return i
        }
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            if (s.optString("name") == idOrName) return i
        }
        return -1
    }

    fun list(ctx: Context): JSONObject {
        val arr = loadAll(ctx)
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            out.put(
                JSONObject()
                    .put("id", s.optString("id"))
                    .put("name", s.optString("name"))
                    .put("pkg", s.optString("pkg"))
                    .put("success", s.optInt("success"))
                    .put("fail", s.optInt("fail"))
                    .put("degraded", s.optBoolean("degraded"))
            )
        }
        return JSONObject().put("skills", out)
    }

    fun get(ctx: Context, idOrName: String): JSONObject {
        val arr = loadAll(ctx)
        val idx = findIndex(arr, idOrName)
        if (idx < 0) throw CmdException("skill_not_found", "Skill not found: $idOrName")
        return JSONObject().put("skill", arr.getJSONObject(idx))
    }

    fun find(ctx: Context, idOrName: String): JSONObject? {
        val arr = loadAll(ctx)
        val idx = findIndex(arr, idOrName)
        return if (idx < 0) null else arr.getJSONObject(idx)
    }

    /** Save/overwrite a skill after shape validation; blocked-app skills are rejected. */
    fun put(ctx: Context, skillRaw: JSONObject): JSONObject {
        val skill = validate(skillRaw)
        synchronized(this) {
            val arr = loadAll(ctx)
            val idx = findIndex(arr, skill.optString("id"))
            if (idx >= 0) {
                // Keep the old statistics when overwriting the same shape.
                val old = arr.getJSONObject(idx)
                if (!skill.has("success")) skill.put("success", old.optInt("success"))
                if (!skill.has("fail")) skill.put("fail", old.optInt("fail"))
                if (!skill.has("degraded")) skill.put("degraded", old.optBoolean("degraded"))
                if (!skill.has("consec_fail")) skill.put("consec_fail", old.optInt("consec_fail"))
                arr.put(idx, skill)
            } else {
                arr.put(skill)
            }
            saveAll(ctx, arr)
        }
        Audit.add(ctx, "skill_put", "Skill ${skill.optString("name")} (${skill.optString("id")}) saved", "ok")
        return JSONObject().put("id", skill.optString("id")).put("name", skill.optString("name"))
    }

    fun delete(ctx: Context, idOrName: String): JSONObject {
        synchronized(this) {
            val arr = loadAll(ctx)
            val idx = findIndex(arr, idOrName)
            if (idx < 0) throw CmdException("skill_not_found", "Skill not found: $idOrName")
            val id = arr.getJSONObject(idx).optString("id")
            arr.remove(idx)
            saveAll(ctx, arr)
            return JSONObject().put("deleted", true).put("id", id)
        }
    }

    /** Record a replay result: success -> success++/post_fp; failure -> fail++, degraded at >=2 in a row. */
    fun recordReplay(ctx: Context, id: String, ok: Boolean, postFp: String?) {
        synchronized(this) {
            val arr = loadAll(ctx)
            val idx = findIndex(arr, id)
            if (idx < 0) return
            val s = arr.getJSONObject(idx)
            if (ok) {
                s.put("success", s.optInt("success") + 1)
                s.put("consec_fail", 0)
                s.put("degraded", false)
                if (!postFp.isNullOrEmpty()) s.put("post_fp", postFp)
            } else {
                val consec = s.optInt("consec_fail") + 1
                s.put("fail", s.optInt("fail") + 1)
                s.put("consec_fail", consec)
                s.put("degraded", consec >= 2)
            }
            arr.put(idx, s)
            saveAll(ctx, arr)
        }
    }

    private fun validate(raw: JSONObject): JSONObject {
        val name = raw.optString("name").trim()
        if (name.isEmpty()) throw CmdException("internal", "Skill has no name")
        val pkg = raw.optString("pkg").trim()
        if (pkg.isEmpty()) throw CmdException("internal", "Skill has no pkg")
        if (Guard.isBlocked(pkg)) {
            throw CmdException("blocked_app", "Skill for blocked app $pkg rejected")
        }
        val steps = raw.optJSONArray("steps")
            ?: throw CmdException("internal", "Skill has no steps")
        if (steps.length() == 0 || steps.length() > BatchParser.MAX_STEPS) {
            throw CmdException("internal", "Skill steps must be 1..${BatchParser.MAX_STEPS}")
        }
        for (i in 0 until steps.length()) {
            val st = steps.optJSONObject(i)
                ?: throw CmdException("internal", "Skill step $i is not an object")
            val op = st.optString("do").trim().lowercase()
            if (op.isEmpty()) throw CmdException("internal", "Skill step $i has no do")
            if (op !in BatchParser.KNOWN_OPS && op !in ProgramParser.NEW_OPS &&
                op !in setOf("tap", "input", "wait_text", "assert_text")
            ) {
                throw CmdException("internal", "Skill step $i unknown do: $op")
            }
        }
        var id = raw.optString("id").trim()
        if (id.isEmpty()) {
            id = "sk-" + SidLogic.sha256Hex("$name|$pkg|${System.currentTimeMillis()}").take(8)
        }
        if (!Regex("^sk-[0-9a-f]{8}$").matches(id)) {
            throw CmdException("internal", "Skill id must be sk-<8hex>: $id")
        }
        val out = JSONObject(raw.toString())
        out.put("id", id)
        out.put("name", name)
        out.put("pkg", pkg)
        if (!out.has("params")) out.put("params", JSONArray())
        if (!out.has("pre_fp")) out.put("pre_fp", "")
        if (!out.has("pre_sids")) out.put("pre_sids", JSONArray())
        if (!out.has("post_fp")) out.put("post_fp", "")
        if (!out.has("created_ms")) out.put("created_ms", System.currentTimeMillis())
        if (!out.has("success")) out.put("success", 0)
        if (!out.has("fail")) out.put("fail", 0)
        if (!out.has("degraded")) out.put("degraded", false)
        if (!out.has("consec_fail")) out.put("consec_fail", 0)
        return out
    }

    // ---------- Last trajectory (§3) ----------

    @Synchronized
    fun saveTrajectory(ctx: Context, trajectory: JSONObject) {
        try {
            File(ctx.filesDir, TRAJECTORY_FILE).writeText(trajectory.toString(), Charsets.UTF_8)
        } catch (e: Exception) { /* the trajectory is a candidate; a save failure must not fail the program */ }
    }

    fun lastTrajectory(ctx: Context): JSONObject {
        val f = File(ctx.filesDir, TRAJECTORY_FILE)
        if (!f.exists()) {
            throw CmdException("internal", "No successful program trajectory yet")
        }
        val traj = try {
            JSONObject(f.readText(Charsets.UTF_8))
        } catch (e: Exception) {
            throw CmdException("internal", "Stored trajectory is corrupt")
        }
        return JSONObject().put("trajectory", traj)
    }
}
