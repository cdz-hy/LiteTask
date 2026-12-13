package com.litetask.app.data.ai

import com.litetask.app.data.model.AMapRouteSupport
import com.litetask.app.data.model.Category
import com.litetask.app.data.model.Task
import com.litetask.app.data.model.TaskComponentRegistry
import com.litetask.app.data.model.UserLocationEntity
import com.litetask.app.data.model.displayName
import com.litetask.app.data.model.toTaskComponentsSafe
import com.litetask.app.data.repository.TaskRepositoryImpl
import com.litetask.app.util.AppLocaleManager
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
        val isZh = AppLocaleManager.isChinese()
        val tools = JSONArray()

        // 1. get_recent_tasks
        tools.put(JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", "get_recent_tasks")
                put(
                    "description",
                    if (isZh) "[必读]获取最近的任务列表。仅当用户提及‘最近’、‘刚才’或未指明具体任务但意图涉及现有日程时使用。你可以通过 limit 决定查几条(最大50)。如果没有找到想要的，请扩大 limit 再次(多次)调用或改用 search_tasks 工具。"
                    else "Fetch recent tasks. Use only when the user refers to recent tasks or an existing task without specifying an exact title. Adjust limit (up to 50) or use search_tasks if not found."
                )
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("status", JSONObject().apply {
                            put("type", "string")
                            put("enum", JSONArray(listOf("completed", "incomplete", "expired")))
                            put(
                                "description",
                                if (isZh) "限选：completed, incomplete, expired。默认查询待办事项。"
                                else "Filter by completed, incomplete, or expired. Defaults to incomplete."
                            )
                        })
                        put("limit", JSONObject().apply {
                            put("type", "integer")
                            put(
                                "description",
                                if (isZh) "需要查询返回的条数，范围 1 到 50。如果没有找到相关的，你可以重新调用此参数。"
                                else "Max items to return (1-50). Increase on retry if needed."
                            )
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
                put(
                    "description",
                    if (isZh) "[关键]精准检索任务简报。当你判定用户意图涉及特定任务时使用。仅返回 ID、标题等核心信息以节省 token。若需完整详情请调用 get_task_details。"
                    else "Search task briefs by keyword. Returns IDs, titles, categories and deadlines. Call get_task_details if full details are needed."
                )
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("keyword", JSONObject().apply {
                            put("type", "string")
                            put(
                                "description",
                                if (isZh) "关键词，如‘会议’、‘报告’等"
                                else "Search keyword, e.g. 'meeting', 'report'"
                            )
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
                put(
                    "description",
                    if (isZh) "获取单个任务的完整详细信息（包括完整描述等）。仅在 search_tasks 或 get_recent_tasks 获得的简报不足以支持决策时调用。"
                    else "Fetch full details (description, components) for a single task when summary fields are insufficient."
                )
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("taskId", JSONObject().apply {
                            put("type", "integer")
                            put("description", if (isZh) "任务的唯一 ID" else "Unique task ID")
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
                put(
                    "description",
                    if (isZh) "获取分类体系。当用户提到的任务类型不在常见认知范围内，或你想确保分类 ID 100% 正确时调用。"
                    else "List available task categories to ensure accurate classification."
                )
                put("parameters", JSONObject().apply { put("type", "object"); put("properties", JSONObject()) })
            })
        })

        // 5. get_user_location
        tools.put(JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", "get_user_location")
                put(
                    "description",
                    if (isZh) "[谨慎使用]获取设备当前经纬度坐标。用于所有位置相关的辅助计算。输出格式: 'lng,lat'。"
                    else "Fetch current GPS coordinates ('lng,lat') and saved anchors. Use only when task requires location context."
                )
                put("parameters", JSONObject().apply { put("type", "object"); put("properties", JSONObject()) })
            })
        })

        // 6. search_nearby_location
        tools.put(JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", "search_nearby_location")
                put(
                    "description",
                    if (isZh) "[地点模糊时使用]根据关键词在当前位置或常用位置锚点周边搜索真实POI。返回名称、地址、adcode与精确坐标(lng,lat)，请择优采纳并在destination中填入完整对象。"
                    else "Search nearby POIs around live GPS or saved anchors when destination is vague (e.g. parcel locker, pharmacy). Populate full coordinates into destination."
                )
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("keyword", JSONObject().apply {
                            put("type", "string")
                            put(
                                "description",
                                if (isZh) "用户想要寻找的地标或店铺名，如‘菜鸟驿站’、‘三甲医院’"
                                else "Landmark or place keyword to search nearby"
                            )
                        })
                        put("radius", JSONObject().apply {
                            put("type", "integer")
                            put(
                                "description",
                                if (isZh) "搜索半径(米)，默认50000"
                                else "Search radius in meters (default 50000)"
                            )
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
                put(
                    "description",
                    if (isZh) "将具体地名或详细地址（如‘北京南站’、‘清华大学西门’）解析为精确经纬度坐标、标准地址及adcode，以便直接挂载精准地图组件。"
                    else "Geocode an explicit place name or street address into coordinates, formatted address, and adcode."
                )
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("address", JSONObject().apply {
                            put("type", "string")
                            put(
                                "description",
                                if (isZh) "具体地名、小区、高校或标准地址"
                                else "Specific place name or street address"
                            )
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
                put(
                    "description",
                    if (isZh) "规划从起点(不传起点则自动使用当前定位或常用位置锚点)到目的地的真实路线耗时与距离，适用于判断何时出发或补充提前量提醒。"
                    else "Calculate travel duration and distance from origin (defaults to live GPS or saved anchor) to destination for departure reminders."
                )
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("origin_lng", JSONObject().apply { put("type", "number"); put("description", if (isZh) "起点经度(可选)" else "Origin longitude (optional)") })
                        put("origin_lat", JSONObject().apply { put("type", "number"); put("description", if (isZh) "起点纬度(可选)" else "Origin latitude (optional)") })
                        put("dest_lng", JSONObject().apply { put("type", "number"); put("description", if (isZh) "目的地经度" else "Destination longitude") })
                        put("dest_lat", JSONObject().apply { put("type", "number"); put("description", if (isZh) "目的地纬度" else "Destination latitude") })
                        put("mode", JSONObject().apply {
                            put("type", "string")
                            put("enum", JSONArray(listOf("driving", "transit", "walking", "bicycling")))
                            put("description", if (isZh) "出行方式: driving/transit/walking/bicycling" else "Travel mode: driving/transit/walking/bicycling")
                        })
                        put("adcode", JSONObject().apply { put("type", "string"); put("description", if (isZh) "目的地行政区码(可选)" else "Destination adcode (optional)") })
                    })
                    put("required", JSONArray(listOf("dest_lng", "dest_lat")))
                })
            })
        })

        return tools
    }

    suspend fun handleToolCall(name: String, args: JSONObject): String {
        val isZh = AppLocaleManager.isChinese()
        return when (name) {
            "get_recent_tasks" -> {
                val status = args.optString("status")
                val requestedLimit = args.optInt("limit", 10)
                val tasks = taskRepository.getRecentTasksWithLimit(status, requestedLimit)
                
                if (tasks.isEmpty()) {
                    return if (isZh) {
                        "当前分类下未找到任何任务。如果确信有任务存在，请扩大 limit 参数数量再次尝试，或考虑更换 status 状态。"
                    } else {
                        "No tasks found for this filter. Try increasing limit or changing status if needed."
                    }
                }
                
                val array = JSONArray()
                tasks.forEach { composite ->
                    array.put(JSONObject().apply {
                        put("id", composite.task.id)
                        put("title", composite.task.title)
                        put("category", composite.category?.displayName(isZh) ?: if (isZh) "默认" else "Default")
                        put("deadline", SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(Date(composite.task.deadline)))
                    })
                }
                
                if (tasks.size < requestedLimit) {
                    if (isZh) {
                        "成功查找到 ${tasks.size} 条数据（已返回该分类下所有历史数据，无更多数据可查）:\n$array"
                    } else {
                        "Found ${tasks.size} tasks (all matching records returned):\n$array"
                    }
                } else {
                    if (isZh) {
                        "成功查找到最近的 ${tasks.size} 条数据。如果还需要看更早的数据，请在下一次调用时扩大 limit (\n$array)"
                    } else {
                        "Found ${tasks.size} recent tasks. Increase limit if older records are needed:\n$array"
                    }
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
                        put("category", composite.category?.displayName(isZh) ?: if (isZh) "默认" else "Default")
                        put("deadline", SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(Date(composite.task.deadline)))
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
                        put("description", tasks.task.description)
                        put("category", tasks.category?.displayName(isZh) ?: if (isZh) "默认" else "Default")
                        put("startTime", SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(tasks.task.startTime)))
                        put("endTime", SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(tasks.task.deadline)))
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
                    if (isZh) "任务 ID 为 $taskId 的任务不存在。" else "Task ID $taskId not found."
                }
            }
            "get_categories" -> {
                val categories = categoryRepository.getAllCategoriesSync()
                categories.joinToString(", ") { "${it.displayName(isZh)} (ID: ${it.id})" }
            }
            "get_user_location" -> handleGetUserLocation()
            "search_nearby_location" -> handleSearchNearbyLocation(args)
            "geocode_location" -> handleGeocodeLocation(args)
            "calculate_route" -> handleCalculateRoute(args)
            else -> if (isZh) "未知工具" else "Unknown tool"
        }
    }

    private suspend fun resolveOriginCoord(): Pair<String, Pair<Double, Double>>? {
        val isZh = AppLocaleManager.isChinese()
        val live = locationProvider.getCurrentLocation()
        if (live != null) {
            return (if (isZh) "当前GPS位置" else "Live GPS") to (live.longitude to live.latitude)
        }
        val anchor = selectFallbackOriginLocation(userLocationDao.getAllLocationsSync())
        if (anchor != null) {
            val label = if (isZh) "常用锚点[${anchor.name}]" else "Saved Anchor [${anchor.name}]"
            return label to (anchor.longitude to anchor.latitude)
        }
        return null
    }

    private suspend fun handleGetUserLocation(): String {
        val isZh = AppLocaleManager.isChinese()
        val location = locationProvider.getCurrentLocation()
        val anchorsSummary = buildUserAnchorsSummary(userLocationDao.getAllLocationsSync())
        return buildString {
            if (location != null) {
                append(if (isZh) "实时定位: ${location.longitude},${location.latitude}" else "Live GPS: ${location.longitude},${location.latitude}")
            } else {
                append(
                    if (!locationProvider.hasLocationPermission()) {
                        if (isZh) "无法获取实时GPS：缺少定位权限" else "Unable to get live GPS: location permission missing"
                    } else {
                        if (isZh) "无法获取实时GPS：定位未开启或信号较弱" else "Unable to get live GPS: location disabled or weak signal"
                    }
                )
            }
            if (anchorsSummary.isNotBlank()) {
                append(if (isZh) "\n已记录常用空间锚点：$anchorsSummary" else "\nSaved anchor locations: $anchorsSummary")
            }
        }
    }

    private suspend fun handleSearchNearbyLocation(args: JSONObject): String {
        val isZh = AppLocaleManager.isChinese()
        val keyword = args.optString("keyword").trim()
        val radiusMap = args.optInt("radius", 50000).coerceIn(500, 50000)
        if (keyword.isBlank()) {
            return if (isZh) "参数错误：keyword 不能为空。" else "Parameter error: keyword cannot be empty."
        }

        val amapKey = preferenceManager.getAMapKey()
        if (amapKey.isNullOrBlank()) {
            return if (isZh) {
                "无法进行周边搜索：未配置高德地图API Key。请在设置中配置地图服务。"
            } else {
                "Nearby search unavailable: AMap API key not configured in Settings."
            }
        }

        val origin = resolveOriginCoord()
        if (origin != null) {
            val (originLabel, coords) = origin
            val locStr = "${coords.first},${coords.second}"
            val results = aMapRepository.searchNearby(keyword, locStr, radiusMap)
            if (results.isNotEmpty()) {
                val limit = minOf(4, results.size)
                return buildString {
                    appendLine(
                        if (isZh) {
                            "基于[$originLabel]搜索 '$keyword' 的候选地点(请择优采纳并在destination中回填坐标与adcode):"
                        } else {
                            "Candidate POIs for '$keyword' near [$originLabel] (pick best match and fill coordinates + adcode into destination):"
                        }
                    )
                    for (i in 0 until limit) {
                        val r = results[i]
                        val distInfo = r.distance?.let { if (isZh) "距离:${it}米" else "distance:${it}m" } ?: ""
                        val typeInfo = r.type?.takeIf { it.isNotBlank() }?.let { if (isZh) "类型:$it" else "type:$it" } ?: ""
                        val adcodeInfo = r.adcode?.takeIf { it.isNotBlank() }?.let { "adcode:$it" } ?: ""
                        val prefix = if (isZh) "候选" else "Candidate "
                        appendLine("- $prefix${i + 1}: name=${r.name} | address=${r.address} | lng=${r.lng}, lat=${r.lat} | $adcodeInfo $typeInfo $distInfo")
                    }
                }.trim()
            }
            return if (isZh) {
                "在[$originLabel]附近 $radiusMap 米内未找到 '$keyword'。可扩大 radius 或改用 geocode_location 查询。"
            } else {
                "No results for '$keyword' within ${radiusMap}m of [$originLabel]. Try larger radius or geocode_location."
            }
        }

        // 无定位也无锚点时，降级尝试地理编码具体地名
        val geocoded = aMapRepository.geocodeLocation(keyword)
        if (geocoded != null && geocoded.endLng != 0.0 && geocoded.endLat != 0.0) {
            return if (isZh) {
                "未获取到实时定位，已通过地名编码查得：name=${geocoded.endName} | address=${geocoded.endAddress ?: ""} | lng=${geocoded.endLng}, lat=${geocoded.endLat} | adcode=${geocoded.adcode ?: ""}"
            } else {
                "Geocoded '$keyword' (no live GPS): name=${geocoded.endName} | address=${geocoded.endAddress ?: ""} | lng=${geocoded.endLng}, lat=${geocoded.endLat} | adcode=${geocoded.adcode ?: ""}"
            }
        }
        return if (!locationProvider.hasLocationPermission()) {
            if (isZh) "获取不到当前位置：缺少定位权限，且未找到可用常用锚点。"
            else "Location unavailable: permission missing and no saved anchors found."
        } else {
            if (isZh) "获取不到当前位置且地名未匹配，请直接将该地名原话填入 destination。"
            else "Location unavailable and place could not be geocoded; keep the place name string in destination."
        }
    }

    private suspend fun handleGeocodeLocation(args: JSONObject): String {
        val isZh = AppLocaleManager.isChinese()
        val address = args.optString("address").trim()
        if (address.isBlank()) {
            return if (isZh) "参数错误：address 不能为空。" else "Parameter error: address cannot be empty."
        }
        if (preferenceManager.getAMapKey().isNullOrBlank()) {
            return if (isZh) "未配置高德地图API Key，无法地理编码。" else "AMap API key not configured; cannot geocode."
        }
        val result = aMapRepository.geocodeLocation(address)
            ?: return if (isZh) {
                "未能在地图库中匹配地址 '$address'，可直接保留字符串目的地或尝试 search_nearby_location。"
            } else {
                "No map match for '$address'. Keep string destination or try search_nearby_location."
            }
        val prefix = if (isZh) "地理编码成功" else "Geocoded"
        return "$prefix: name=${result.endName} | address=${result.endAddress ?: address} | lng=${result.endLng}, lat=${result.endLat} | adcode=${result.adcode ?: ""}"
    }

    private suspend fun handleCalculateRoute(args: JSONObject): String {
        val isZh = AppLocaleManager.isChinese()
        if (preferenceManager.getAMapKey().isNullOrBlank()) {
            return if (isZh) "未配置高德地图API Key，无法测算路线。" else "AMap API key not configured; cannot calculate route."
        }
        val destLng = args.optDouble("dest_lng", 0.0)
        val destLat = args.optDouble("dest_lat", 0.0)
        if (destLng == 0.0 || destLat == 0.0) {
            return if (isZh) "参数错误：需要有效的目的地坐标 dest_lng / dest_lat。" else "Parameter error: valid dest_lng / dest_lat required."
        }
        var originLng = args.optDouble("origin_lng", 0.0)
        var originLat = args.optDouble("origin_lat", 0.0)
        var originLabel = if (isZh) "指定起点" else "Specified origin"
        if (originLng == 0.0 || originLat == 0.0) {
            val resolved = resolveOriginCoord()
                ?: return if (isZh) {
                    "无法确定出发位置（无实时GPS且无常用地点锚点），无法估算路程时间。"
                } else {
                    "Origin location unavailable (no live GPS or saved anchors); cannot estimate travel time."
                }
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
        ) ?: return if (isZh) {
            "暂未获取到从[$originLabel]到目标坐标的路线规划结果。"
        } else {
            "No route result found from [$originLabel] to target coordinates."
        }

        val (durationSec, distanceMeters) = routeResult
        val minutes = ((durationSec + 59) / 60).coerceAtLeast(1)
        val summary = AMapRouteSupport.formatEtaSummary(durationSec, distanceMeters)
            ?: if (isZh) "${minutes}分钟" else "${minutes}m"
        return if (isZh) {
            "路线规划成功(方式=$mode, 起点=$originLabel): $summary (约 $minutes 分钟, $distanceMeters 米)。若需提前出门，可在 reminders 中设置如 before_start:${minutes + 10}m。"
        } else {
            "Route calculated (mode=$mode, origin=$originLabel): $summary (~${minutes} min, ${distanceMeters}m). You may set an early reminder like before_start:${minutes + 10}m if needed."
        }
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
