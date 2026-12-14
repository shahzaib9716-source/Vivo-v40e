package android.content

/**
 * Component identity double. The SDK stub's constructor stores nothing, so `flattenToString()`
 * on a stubbed ComponentName yields garbage; production code only ever needs package+class here.
 */
class ComponentName(private val pkg: String?, private val cls: String?) {
    constructor(context: Context, cls: String) : this(context.packageName, cls)
    constructor(pkg: String, cls: Class<*>) : this(pkg, cls.name)
    constructor(context: Context, cls: Class<*>) : this(context.packageName, cls.name)

    fun getPackageName(): String? = pkg
    fun getClassName(): String? = cls
    fun flattenToString(): String = "$pkg/$cls"
    override fun toString(): String = flattenToString()
    override fun equals(other: Any?): Boolean =
        other is ComponentName && other.pkg == pkg && other.cls == cls
    override fun hashCode(): Int = (pkg ?: "").hashCode() * 31 + (cls ?: "").hashCode()
}
