package com.litetask.app.data.ai

import com.litetask.app.data.model.AMapRouteSupport
import com.litetask.app.data.model.Category
import com.litetask.app.data.model.Task
import com.litetask.app.data.model.TaskComponentRegistry
import com.litetask.app.data.model.UserLocationEntity
import com.litetask.app.data.model.toTaskComponentsSafe
import com.litetask.app.data.repository.TaskRepositoryImpl
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.*
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AIAgentAssistant @Inject constructor(
    private val taskRepository: TaskRepositoryImpl,
    private val categoryRepository: com.litetask.app.data.repository.CategoryRepository,
    private val locationProvider: com.litetask.app.util.LocationProvider,
    private val aMapRepository: com.litetask.app.data.repository.AMapRepository,
    private val preferenceManager: com.litetask.app.data.local.PreferenceManager,
    private val userLocationDao: com.litetask.app.data.local.UserLocationDao
) {
    fun getToolsSchema(): JSONArray {
        val tools = JSONArray()

        // 1. get_recent_tasks
        tools.put(JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", "get_recent_tasks")
                put("description", "[必读]获取最近的任务列表。仅当用户提及‘最近’、‘刚才’或未指明具体任务但意图涉及现有日程时使用。你可以通过 limit 决定查几条(最大50)。如果没有找到想要的，请扩大 limit 再次(多次)调用或改用 search_tasks 工具。")
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("status", JSONObject().apply {
                            put("type", "string")
                            put("enum", JSONArray(listOf("completed", "incomplete", "expired")))
                            put("description", "限选：completed, incomplete, expired。默认查询待办事项。")
                        })
                        put("limit", JSONObject().apply {
                            put("type", "integer")
                            put("description", "需要查询返回的条数，范围 1 到 50。如果没有找到相关的，你可以重新调用此参数。")
                        })
                    })
                })
            })
        })

        // 2. search_tasks
        tools.put(JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", "search_tasks")
                put("description", "[关键]精准检索任务简报。当你判定用户意图涉及特定任务时使用。仅返回 ID、标题等核心信息以节省 token。若需完整详情请调用 get_task_details。")
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("keyword", JSONObject().apply {
                            put("type", "string")
                            put("description", "关键词，如‘会议’、‘报告’等")
                        })
                    })
                    put("required", JSONArray(listOf("keyword")))
                })
            })
        })

        // 3. get_task_details
        tools.put(JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", "get_task_details")
                put("description", "获取单个任务的完整详细信息（包括完整描述等）。仅在 search_tasks 或 get_recent_tasks 获得的简报不足以支持决策时调用。")
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("taskId", JSONObject().apply {
                            put("type", "integer")
                            put("description", "任务的唯一 ID")
                        })
                    })
                    put("required", JSONArray(listOf("taskId")))
                })
            })
        })

        // 4. get_categories
        tools.put(JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", "get_categories")
                put("description", "获取分类体系。当用户提到的任务类型不在常见认知范围内，或你想确保分类 ID 100% 正确时调用。")
                put("parameters", JSONObject().apply { put("type", "object"); put("properties", JSONObject()) })
            })
        })

        // 4. get_user_location
        tools.put(JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", "get_user_location")
                put("description", "[谨慎使用]获取设备当前经纬度坐标。用于所有位置相关的辅助计算。输出格式: 'lng,lat'。")
                put("parameters", JSONObject().apply { put("type", "object"); put("properties", JSONObject()) })
            })
        })

        // 6. search_nearby_location
        tools.put(JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", "search_nearby_location")
                put("description", "[地点模糊时使用]根据关键词在当前位置或常用位置锚点周边搜索真实POI。返回名称、地址、adcode与精确坐标(lng,lat)，请择优采纳并在destination中填入完整对象。")
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("keyword", JSONObject().apply {
                            put("type", "string")
                            put("description", "用户想要寻找的地标或店铺名，如‘菜鸟驿站’、‘三甲医院’")
                        })
                        put("radius", JSONObject().apply {
                            put("type", "integer")
                            put("description", "搜索半径(米)，默认50000")
                        })
                    })
                    put("required", JSONArray(listOf("keyword")))
                })
            })
        })

        // 7. geocode_location
        tools.put(JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", "geocode_location")
                put("description", "将具体地名或详细地址（如‘北京南站’、‘清华大学西门’）解析为精确经纬度坐标、标准地址及adcode，以便直接挂载精准地图组件。")
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("address", JSONObject().apply {
                            put("type", "string")
                            put("description", "具体地名、小区、高校或标准地址")
                        })
                    })
                    put("required", JSONArray(listOf("address")))
                })
            })
        })

        // 8. calculate_route
        tools.put(JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", "calculate_route")
                put("description", "规划从起点(不传起点则自动使用当前定位或常用位置锚点)到目的地的真实路线耗时与距离，适用于判断何时出发或补充提前量提醒。")
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("origin_lng", JSONObject().apply { put("type", "number"); put("description", "起点经度(可选)") })
                        put("origin_lat", JSONObject().apply { put("type", "number"); put("description", "起点纬度(可选)") })
                        put("dest_lng", JSONObject().apply { put("type", "number"); put("description", "目的地经度") })
                        put("dest_lat", JSONObject().apply { put("type", "number"); put("description", "目的地纬度") })
                        put("mode", JSONObject().apply {
                            put("type", "string")
                            put("enum", JSONArray(listOf("driving", "transit", "walking", "bicycling")))
                            put("description", "出行方式: driving/transit/walking/bicycling")
                        })
                        put("adcode", JSONObject().apply { put("type", "string"); put("description", "目的地行政区码(可选)") })
                    })
                    put("required", JSONArray(listOf("dest_lng", "dest_lat")))
                })
            })
        })

        return tools
    }

    suspend fun handleToolCall(name: String, args: JSONObject): String {
        return when (name) {
            "get_recent_tasks" -> {
                val status = args.optString("status")
                val requestedLimit = args.optInt("limit", 10)
                val tasks = taskRepository.getRecentTasksWithLimit(status, requestedLimit)
                
                if (tasks.isEmpty()) {
                    return "当前分类下未找到任何任务。如果确信有任务存在，请扩大 limit 参数数量再次尝试，或考虑更换 status 状态。"
                }
                
                val array = JSONArray()
                tasks.forEach { composite ->
                    array.put(JSONObject().apply {
                        put("id", composite.task.id)
                        put("title", composite.task.title)
                        put("category", composite.category?.name ?: "默认")
                        put("deadline", SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(composite.task.deadline)))
                        // 移除 description 和 is_done 以节省 token
                    })
                }
                
                if (tasks.size < requestedLimit) {
                    "成功查找到 ${tasks.size} 条数据（已返回该分类下所有历史数据，无更多数据可查）:\n" + array.toString()
                } else {
                    "成功查找到最近的 ${tasks.size} 条数据。如果还需要看更早的数据，请在下一次调用时扩大 limit (\n" + array.toString() + ")"
                }
            }
            "search_tasks" -> {
                val keyword = args.optString("keyword")
                val tasks = taskRepository.searchTasksSync(keyword)
                val array = JSONArray()
                tasks.forEach { composite ->
                    array.put(JSONObject().apply {
                        put("id", composite.task.id)
                        put("title", composite.task.title)
                        put("category", composite.category?.name ?: "默认")
                        put("deadline", SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(composite.task.deadline)))
                    })
                }
                array.toString()
            }
            "get_task_details" -> {
                val taskId = args.optLong("taskId")
                val tasks = taskRepository.getTaskByIdSync(taskId)
                if (tasks != null) {
                    val comps = tasks.components.toTaskComponentsSafe()
                    JSONObject().apply {
                        put("id", tasks.task.id)
                        put("title", tasks.task.title)
                        put("description", tasks.task.description) // 只有这里返回完整描述
                        put("category", tasks.category?.name ?: "默认")
                        put("startTime", SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(tasks.task.startTime)))
                        put("endTime", SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(tasks.task.deadline)))
                        put("is_done", tasks.task.isDone)
                        if (comps.isNotEmpty()) {
                            val compArr = JSONArray()
                            comps.forEach { comp ->
                                TaskComponentRegistry.toAiJsonObject(comp)?.let { gsonObj ->
                                    compArr.put(JSONObject(gsonObj.toString()))
                                }
                            }
                            if (compArr.length() > 0) {
                                put("components", compArr)
                            }
                        }
                    }.toString()
                } else {
                    "任务 ID 为 $taskId 的任务不存在。"
                }
            }
            "get_categories" -> {
                val categories = categoryRepository.getAllCategoriesSync()
                categories.joinToString(", ") { "${it.name} (ID: ${it.id})" }
            }
            "get_user_location" -> handleGetUserLocation()
            "search_nearby_location" -> handleSearchNearbyLocation(args)
            "geocode_location" -> handleGeocodeLocation(args)
            "calculate_route" -> handleCalculateRoute(args)
            else -> "未知工具"
        }
    }

    private suspend fun resolveOriginCoord(): Pair<String, Pair<Double, Double>>? {
        val live = locationProvider.getCurrentLocation()
        if (live != null) {
            return "当前GPS位置" to (live.longitude to live.latitude)
        }
        val anchor = selectFallbackOriginLocation(userLocationDao.getAllLocationsSync())
        if (anchor != null) {
            return "常用锚点[${anchor.name}]" to (anchor.longitude to anchor.latitude)
        }
        return null
    }

    private suspend fun handleGetUserLocation(): String {
        val location = locationProvider.getCurrentLocation()
        val anchorsSummary = buildUserAnchorsSummary(userLocationDao.getAllLocationsSync())
        return buildString {
            if (location != null) {
                append("实时定位: ${location.longitude},${location.latitude}")
            } else {
                append(
                    if (!locationProvider.hasLocationPermission()) {
                        "无法获取实时GPS：缺少定位权限"
                    } else {
                        "无法获取实时GPS：定位未开启或信号较弱"
                    }
                )
            }
            if (anchorsSummary.isNotBlank()) {
                append("\n已记录常用空间锚点：$anchorsSummary")
            }
        }
    }

    private suspend fun handleSearchNearbyLocation(args: JSONObject): String {
        val keyword = args.optString("keyword").trim()
        val radiusMap = args.optInt("radius", 50000).coerceIn(500, 50000)
        if (keyword.isBlank()) return "参数错误：keyword 不能为空。"

        val amapKey = preferenceManager.getAMapKey()
        if (amapKey.isNullOrBlank()) {
            return "无法进行周边搜索：未配置高德地图API Key。请在设置中配置地图服务。"
        }

        val origin = resolveOriginCoord()
        if (origin != null) {
            val (originLabel, coords) = origin
            val locStr = "${coords.first},${coords.second}"
            val results = aMapRepository.searchNearby(keyword, locStr, radiusMap)
            if (results.isNotEmpty()) {
                val limit = minOf(4, results.size)
                return buildString {
                    appendLine("基于[$originLabel]搜索 '$keyword' 的候选地点(请择优采纳并在destination中回填坐标与adcode):")
                    for (i in 0 until limit) {
                        val r = results[i]
                        val distInfo = r.distance?.let { "距离:${it}米" } ?: ""
                        val typeInfo = r.type?.takeIf { it.isNotBlank() }?.let { "类型:$it" } ?: ""
                        val adcodeInfo = r.adcode?.takeIf { it.isNotBlank() }?.let { "adcode:$it" } ?: ""
                        appendLine("- 候选${i + 1}: name=${r.name} | address=${r.address} | lng=${r.lng}, lat=${r.lat} | $adcodeInfo $typeInfo $distInfo")
                    }
                }.trim()
            }
            return "在[$originLabel]附近 $radiusMap 米内未找到 '$keyword'。可扩大 radius 或改用 geocode_location 查询。"
        }

        // 无定位也无锚点时，降级尝试地理编码具体地名
        val geocoded = aMapRepository.geocodeLocation(keyword)
        if (geocoded != null && geocoded.endLng != 0.0 && geocoded.endLat != 0.0) {
            return "未获取到实时定位，已通过地名编码查得：name=${geocoded.endName} | address=${geocoded.endAddress ?: ""} | lng=${geocoded.endLng}, lat=${geocoded.endLat} | adcode=${geocoded.adcode ?: ""}"
        }
        return if (!locationProvider.hasLocationPermission()) {
            "获取不到当前位置：缺少定位权限，且未找到可用常用锚点。"
        } else {
            "获取不到当前位置且地名未匹配，请直接将该地名原话填入 destination。"
        }
    }

    private suspend fun handleGeocodeLocation(args: JSONObject): String {
        val address = args.optString("address").trim()
        if (address.isBlank()) return "参数错误：address 不能为空。"
        if (preferenceManager.getAMapKey().isNullOrBlank()) {
            return "未配置高德地图API Key，无法地理编码。"
        }
        val result = aMapRepository.geocodeLocation(address)
            ?: return "未能在地图库中匹配地址 '$address'，可直接保留字符串目的地或尝试 search_nearby_location。"
        return "地理编码成功: name=${result.endName} | address=${result.endAddress ?: address} | lng=${result.endLng}, lat=${result.endLat} | adcode=${result.adcode ?: ""}"
    }

    private suspend fun handleCalculateRoute(args: JSONObject): String {
        if (preferenceManager.getAMapKey().isNullOrBlank()) {
            return "未配置高德地图API Key，无法测算路线。"
        }
        val destLng = args.optDouble("dest_lng", 0.0)
        val destLat = args.optDouble("dest_lat", 0.0)
        if (destLng == 0.0 || destLat == 0.0) {
            return "参数错误：需要有效的目的地坐标 dest_lng / dest_lat。"
        }
        var originLng = args.optDouble("origin_lng", 0.0)
        var originLat = args.optDouble("origin_lat", 0.0)
        var originLabel = "指定起点"
        if (originLng == 0.0 || originLat == 0.0) {
            val resolved = resolveOriginCoord()
                ?: return "无法确定出发位置（无实时GPS且无常用地点锚点），无法估算路程时间。"
            originLabel = resolved.first
            originLng = resolved.second.first
            originLat = resolved.second.second
        }
        val mode = AMapRouteSupport.TravelMode.fromCode(args.optString("mode")).code
        val adcode = args.optString("adcode").takeIf { it.isNotBlank() }
        val routeResult = aMapRepository.calculateRoute(
            originLng = originLng,
            originLat = originLat,
            destLng = destLng,
            destLat = destLat,
            mode = mode,
            cityHint = adcode
        ) ?: return "暂未获取到从[$originLabel]到目标坐标的路线规划结果。"

        val (durationSec, distanceMeters) = routeResult
        val minutes = ((durationSec + 59) / 60).coerceAtLeast(1)
        val summary = AMapRouteSupport.formatEtaSummary(durationSec, distanceMeters) ?: "${minutes}分钟"
        return "路线规划成功(方式=$mode, 起点=$originLabel): $summary (约 $minutes 分钟, $distanceMeters 米)。若需提前出门，可在 reminders 中设置如 before_start:${minutes + 10}m。"
    }

    suspend fun parseAgentOutputResult(
        content: String,
        originalText: String,
        categories: List<Category>,
        options: AiTaskParseOptions = AiTaskParseOptions()
    ): Result<List<Task>> = AiTaskComponentParser.parseTaskArrayFromAiOutput(
        rawContent = content,
        originalText = originalText,
        categories = categories,
        options = options,
        existingTaskLookup = { id -> taskRepository.getTaskByIdSync(id)?.task }
    )

    suspend fun parseAgentOutput(content: String, originalText: String, categories: List<Category>): List<Task> {
        return parseAgentOutputResult(content, originalText, categories).getOrDefault(emptyList())
    }

    companion object {
        internal fun selectFallbackOriginLocation(locations: List<UserLocationEntity>): UserLocationEntity? {
            return locations
                .filter { it.latitude != 0.0 && it.longitude != 0.0 }
                .sortedWith(
                    compareByDescending<UserLocationEntity> {
                        when (it.locationType) {
                            UserLocationEntity.TYPE_HOME -> 3
                            UserLocationEntity.TYPE_WORK, UserLocationEntity.TYPE_SCHOOL -> 2
                            else -> 1
                        }
                    }.thenByDescending { it.originCount + it.destinationCount }
                )
                .firstOrNull()
        }

        internal fun buildUserAnchorsSummary(locations: List<UserLocationEntity>): String {
            return locations
                .filter { it.latitude != 0.0 && it.longitude != 0.0 }
                .take(4)
                .joinToString("；") { loc ->
                    "${loc.locationType}:${loc.name}(${loc.longitude},${loc.latitude})"
                }
        }
    }
}
