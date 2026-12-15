package com.ol.questshell.physics

import com.meta.spatial.core.Entity
import com.meta.spatial.core.Vector3
import com.meta.spatial.physics.BallSocketConstraint
import com.meta.spatial.physics.CollisionShapeType
import com.meta.spatial.physics.FixedConstraint
import com.meta.spatial.physics.FrictionObject
import com.meta.spatial.physics.HingeConstraint
import com.meta.spatial.physics.Physics
import com.meta.spatial.physics.PhysicsCollisionCallbackEventArgs
import com.meta.spatial.physics.PhysicsFeature
import com.meta.spatial.physics.PhysicsState
import com.meta.spatial.physics.SpringConstraint
import com.ol.questshell.protocol.BridgeClient
import com.ol.questshell.protocol.ProtocolModels
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class PhysicsManager(
    private val physicsFeatureProvider: () -> PhysicsFeature?,
    private val bridge: BridgeClient,
    private val entityResolver: (String) -> Entity?
) {
    private val constraints = ConcurrentHashMap<String, Entity>()
    private val collisionRegistered = ConcurrentHashMap.newKeySet<Long>()
    private val entityIdToName = ConcurrentHashMap<Long, String>()

    fun configure(params: JSONObject): JSONObject {
        val pf = physicsFeatureProvider()
            ?: throw IllegalStateException("PhysicsFeature not initialized")

        if (params.has("gravity")) {
            pf.setGravity(ProtocolModels.parseVector3(params.optJSONArray("gravity"), Vector3(0f, -9.81f, 0f)))
        }
        if (params.has("debugLines")) {
            pf.enablePhysicsDebugLines(params.optBoolean("debugLines", false))
        }
        if (params.has("sleepLinear") || params.has("sleepAngular")) {
            val sl = params.optDouble("sleepLinear", 0.05).toFloat()
            val sa = params.optDouble("sleepAngular", 0.05).toFloat()
            pf.setSleepSettings(sl, sa)
        }
        return JSONObject().apply {
            put("gravity", ProtocolModels.vector3ToJson(pf.getGravity()))
        }
    }

    fun setBody(params: JSONObject): JSONObject {
        val id = params.optString("id", "").ifBlank {
            throw IllegalArgumentException("Missing 'id' for physics.setBody")
        }
        val entity = entityResolver(id) ?: throw NoSuchElementException("Entity '$id' not found")
        entityIdToName[entity.id] = id

        val existing = entity.tryGetComponent<Physics>()
        val state = when (params.optString("state", existing?.state?.name ?: "dynamic").lowercase()) {
            "static" -> PhysicsState.STATIC
            "kinematic" -> PhysicsState.KINEMATIC
            else -> PhysicsState.DYNAMIC
        }
        val shape = params.optString("shape", existing?.shape ?: "box").lowercase()
        val shapeType = when (params.optString("collisionShapeType", existing?.collisionShapeType?.name ?: "primitive").lowercase()) {
            "triangle_mesh" -> CollisionShapeType.TRIANGLE_MESH
            "convex_hull" -> CollisionShapeType.CONVEX_HULL
            "convex_decomposition" -> CollisionShapeType.CONVEX_DECOMPOSITION
            "compound" -> CollisionShapeType.COMPOUND
            else -> CollisionShapeType.PRIMITIVE
        }

        val dimensions = if (params.has("dimensions")) {
            ProtocolModels.parseVector3(params.optJSONArray("dimensions"), Vector3(0.2f, 0.2f, 0.2f))
        } else existing?.dimensions ?: Vector3(0.2f, 0.2f, 0.2f)

        val linearVel = if (params.has("linearVelocity")) {
            ProtocolModels.parseVector3(params.optJSONArray("linearVelocity"), Vector3(0f, 0f, 0f))
        } else existing?.linearVelocity ?: Vector3(0f, 0f, 0f)

        val angularVel = if (params.has("angularVelocity")) {
            ProtocolModels.parseVector3(params.optJSONArray("angularVelocity"), Vector3(0f, 0f, 0f))
        } else existing?.angularVelocity ?: Vector3(0f, 0f, 0f)

        val applyForce = if (params.has("applyForce")) {
            ProtocolModels.parseVector3(params.optJSONArray("applyForce"), Vector3(0f, 0f, 0f))
        } else Vector3(0f, 0f, 0f)

        val density = params.optDouble("density", (existing?.density ?: 1.0f).toDouble()).toFloat()
        val restitution = params.optDouble("restitution", (existing?.restitution ?: 0.5f).toDouble()).toFloat().coerceIn(0f, 1.5f)
        val frictionVal = params.optDouble("friction", 0.5).toFloat().coerceIn(0f, 2f)
        val linearDamping = params.optDouble("linearDamping", (existing?.linearDamping ?: 0.05f).toDouble()).toFloat()
        val angularDamping = params.optDouble("angularDamping", (existing?.angularDamping ?: 0.05f).toDouble()).toFloat()
        val allowSleeping = params.optBoolean("allowSleeping", existing?.allowSleeping ?: true)

        val phys = Physics(
            linearVelocity = linearVel,
            angularVelocity = angularVel,
            dimensions = dimensions,
            shape = shape,
            densityInternal = density,
            applyForce = applyForce,
            restitution = restitution,
            frictionInternal = Vector3(frictionVal, frictionVal, frictionVal),
            linearDamping = linearDamping,
            angularDamping = angularDamping,
            allowSleeping = allowSleeping,
            state = state,
            collisionShapeType = shapeType,
            collisionMeshNode = params.optString("collisionMeshNode", existing?.collisionMeshNode ?: ""),
            maxConvexHulls = params.optInt("maxConvexHulls", existing?.maxConvexHulls ?: 8)
        )
        if (params.has("friction")) {
            phys.friction = FrictionObject(frictionVal)
        }
        entity.setComponent(phys)

        if (params.optBoolean("enableCollisionEvents", false) && collisionRegistered.add(entity.id)) {
            entity.registerEventListener<PhysicsCollisionCallbackEventArgs>(
                PhysicsCollisionCallbackEventArgs.EVENT_NAME
            ) { ent, args ->
                val otherId = entityIdToName[args.collidedEntity.id] ?: args.collidedEntity.id.toString()
                bridge.sendEvent("physics.collision", JSONObject().apply {
                    put("id", entityIdToName[ent.id] ?: ent.id.toString())
                    put("entityId", ent.id)
                    put("collidedId", otherId)
                    put("collidedEntityId", args.collidedEntity.id)
                    put("position", ProtocolModels.vector3ToJson(args.collisionPosition))
                    put("normal", ProtocolModels.vector3ToJson(args.collisionNormal))
                    put("impulse", args.impulse.toDouble())
                })
            }
        }

        return JSONObject().apply {
            put("id", id)
            put("entityId", entity.id)
            put("state", state.name.lowercase())
            put("shape", shape)
        }
    }

    fun removeBody(params: JSONObject): JSONObject {
        val id = params.optString("id", "")
        val entity = entityResolver(id) ?: throw NoSuchElementException("Entity '$id' not found")
        entity.tryRemoveComponent<Physics>()
        return JSONObject().put("id", id).put("removed", true)
    }

    fun addConstraint(params: JSONObject): JSONObject {
        val id = params.optString("id", "").ifBlank { "cst-${UUID.randomUUID().toString().take(8)}" }
        val type = params.optString("type", "fixed").lowercase()
        val entityAId = params.optString("entityA", "")
        val entityBId = params.optString("entityB", "")
        val entA = entityResolver(entityAId) ?: throw NoSuchElementException("entityA '$entityAId' not found")
        val entB = entityResolver(entityBId) ?: throw NoSuchElementException("entityB '$entityBId' not found")

        val anchorA = ProtocolModels.parseVector3(params.optJSONArray("anchorA"), Vector3(0f, 0f, 0f))
        val anchorB = ProtocolModels.parseVector3(params.optJSONArray("anchorB"), Vector3(0f, 0f, 0f))
        val breakForce = params.optDouble("breakForce", -1.0).toFloat()
        val breakTorque = params.optDouble("breakTorque", -1.0).toFloat()

        constraints.remove(id)?.destroy()
        val cEnt = Entity.create()
        when (type) {
            "fixed" -> cEnt.setComponent(FixedConstraint(entA, entB, anchorA, anchorB, breakForce, breakTorque))
            "hinge" -> {
                val axis = ProtocolModels.parseVector3(params.optJSONArray("axis"), Vector3(0f, 1f, 0f))
                cEnt.setComponent(HingeConstraint(entA, entB, anchorA, anchorB, breakForce, breakTorque, false, axis))
            }
            "ball_socket", "ballsocket" -> cEnt.setComponent(
                BallSocketConstraint(entA, entB, anchorA, anchorB, breakForce, breakTorque)
            )
            "spring" -> {
                val stiffness = params.optDouble("stiffness", 50.0).toFloat()
                val damping = params.optDouble("damping", 2.0).toFloat()
                val restLength = params.optDouble("restLength", 0.5).toFloat()
                cEnt.setComponent(
                    SpringConstraint(entA, entB, anchorA, anchorB, breakForce, breakTorque, false, stiffness, damping, restLength)
                )
            }
            else -> {
                cEnt.destroy()
                throw IllegalArgumentException("Unsupported constraint type: $type")
            }
        }
        constraints[id] = cEnt
        return JSONObject().put("id", id).put("type", type)
    }

    fun removeConstraint(params: JSONObject): JSONObject {
        val id = params.optString("id", "")
        val ent = constraints.remove(id) ?: throw NoSuchElementException("Constraint '$id' not found")
        ent.destroy()
        return JSONObject().put("id", id).put("removed", true)
    }

    fun clearConstraints(): JSONObject {
        val n = constraints.size
        constraints.values.forEach { it.destroy() }
        constraints.clear()
        return JSONObject().put("clearedConstraints", n)
    }
}
