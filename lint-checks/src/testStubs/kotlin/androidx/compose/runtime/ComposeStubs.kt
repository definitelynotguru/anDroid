package androidx.compose.runtime

@Target(AnnotationTarget.FUNCTION, AnnotationTarget.TYPE, AnnotationTarget.TYPE_PARAMETER, AnnotationTarget.PROPERTY_GETTER)
annotation class Composable
interface Composer
interface MutableState<T> { var value: T }
interface MutableIntState { var intValue: Int }
class SnapshotStateMap<K, V> : LinkedHashMap<K, V>()

fun <T> mutableStateOf(value: T): MutableState<T> = error("stub")
fun mutableIntStateOf(value: Int): MutableIntState = error("stub")
fun <K, V> mutableStateMapOf(): SnapshotStateMap<K, V> = error("stub")
operator fun <T> MutableState<T>.getValue(thisObj: Any?, property: Any?): T = value
operator fun <T> MutableState<T>.setValue(thisObj: Any?, property: Any?, value: T) {}
operator fun MutableIntState.getValue(thisObj: Any?, property: Any?): Int = intValue
operator fun MutableIntState.setValue(thisObj: Any?, property: Any?, value: Int) {}

@Composable
inline fun <T> remember(calculation: () -> T): T = calculation()

@Composable
inline fun <T> remember(key1: Any?, calculation: () -> T): T = calculation()

@Composable
inline fun <T> key(vararg keys: Any?, block: @Composable () -> T): T = block()
