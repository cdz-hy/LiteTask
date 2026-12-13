package com.litetask.app.data.model

import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.ColumnInfo

import androidx.annotation.Keep
import com.google.gson.annotations.SerializedName
import com.litetask.app.util.AppLocaleManager

@Keep
@Entity(tableName = "categories")
data class Category(
    @SerializedName("id", alternate = ["a"])
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    @SerializedName("name", alternate = ["b"])
    @ColumnInfo(name = "name")
    val name: String,

    @SerializedName("color_hex", alternate = ["c"])
    @ColumnInfo(name = "color_hex")
    val colorHex: String,

    @SerializedName("icon_name", alternate = ["d"])
    @ColumnInfo(name = "icon_name")
    val iconName: String = "default", // 预留字段，用于图标

    @SerializedName("is_default", alternate = ["e"])
    @ColumnInfo(name = "is_default")
    val isDefault: Boolean = false // 是否为预置分类（不可删除）
)

/**
 * 解析分类显示名称：预置的 4 大默认分类若未手动改名，自动随应用语言显示中文或英文；
 * 用户自定义分类或改名后的分类保留原名称。
 */
fun Category.displayName(isChinese: Boolean = AppLocaleManager.isChinese()): String {
    if (!isDefault) return name
    return when (name.trim().lowercase()) {
        "工作", "work" -> if (isChinese) "工作" else "Work"
        "生活", "life" -> if (isChinese) "生活" else "Life"
        "学习", "study" -> if (isChinese) "学习" else "Study"
        "紧急", "urgent" -> if (isChinese) "紧急" else "Urgent"
        else -> name
    }
}

fun Category.canonicalKey(): String {
    val cleaned = name.trim()
    if (!isDefault) return cleaned
    return when (cleaned.lowercase()) {
        "工作", "work" -> "__default_work__"
        "生活", "life" -> "__default_life__"
        "学习", "study" -> "__default_study__"
        "紧急", "urgent" -> "__default_urgent__"
        else -> cleaned
    }
}
