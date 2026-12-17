package dev.hivens.skinema.libav

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The foreign surface, recorded as it is built.
 *
 * A GraalVM native image resolves only the foreign calls registered at build
 * time, so the shipped metadata has to name every downcall shape and every
 * upcall this library can create. Written by hand that file goes stale the
 * first time a binding is added, and the failure lands in a consumer's native
 * build rather than here -- so the file is generated from what the bindings
 * themselves record, and a test compares it against the committed copy.
 *
 * What it costs at run time is this list: the distinct descriptors bound in the
 * process, a few kilobytes, kept for its lifetime.
 */
internal object Foreign {

    private val downcalls = CopyOnWriteArrayList<FunctionDescriptor>()

    /**
     * Records [descriptor] as a shape this process binds a downcall handle
     * with, and hands it back. Called from the one place in each binding
     * object that reaches [Linker.downcallHandle], so a handle cannot be bound
     * without its shape being recorded.
     */
    fun downcall(descriptor: FunctionDescriptor): FunctionDescriptor {
        downcalls += descriptor
        return descriptor
    }

    /** Every downcall shape bound so far, which covers a binding object once its class is initialised. */
    val downcallDescriptors: List<FunctionDescriptor> get() = downcalls.toList()
}

/**
 * A native callback, declared where the code that installs it lives.
 *
 * Two things about one have to reach a native image: the [descriptor], which
 * the image needs to build the stub for, and -- where the target is looked up
 * through a [MethodHandles.Lookup] -- the method itself, which an image keeps
 * only when it is registered for reflection. Both come from here, and a
 * declaration registers itself when its owner's class is initialised, so a
 * callback this library can create cannot be missing from the metadata.
 *
 * The lookup is the caller's rather than this file's on purpose: the targets
 * stay as private as they were, and a lookup made here could not see them.
 */
internal sealed class Upcall(val descriptor: FunctionDescriptor) {

    init {
        @Suppress("LeakingThis")
        declared += this
    }

    /** The class carrying the target method, or null when there is no method to keep. */
    open val owner: Class<*>? get() = null

    /** The target method a native image must keep, or null when there is none. */
    open val method: String? get() = null

    protected fun stubOf(handle: MethodHandle, arena: Arena): MemorySegment =
        Linker.nativeLinker().upcallStub(handle, descriptor, arena)

    /** A static method, as [MethodHandles.Lookup.findStatic] resolves it. */
    class Static(
        override val owner: Class<*>,
        override val method: String,
        descriptor: FunctionDescriptor,
    ) : Upcall(descriptor) {
        fun stub(lookup: MethodHandles.Lookup, arena: Arena): MemorySegment =
            stubOf(lookup.findStatic(owner, method, descriptor.toMethodType()), arena)
    }

    /** An instance method, bound to the receiver that installs the stub. */
    class Bound(
        override val owner: Class<*>,
        override val method: String,
        descriptor: FunctionDescriptor,
    ) : Upcall(descriptor) {
        fun stub(lookup: MethodHandles.Lookup, receiver: Any, arena: Arena): MemorySegment =
            stubOf(lookup.bind(receiver, method, descriptor.toMethodType()), arena)
    }

    /**
     * A callback that does nothing, which is a whole answer where a native
     * library takes no NULL for one. [MethodHandles.empty] IS the no-op, so
     * there is no method to register -- only the shape.
     */
    class Empty(descriptor: FunctionDescriptor) : Upcall(descriptor) {
        fun stub(arena: Arena): MemorySegment = stubOf(MethodHandles.empty(descriptor.toMethodType()), arena)
    }

    internal companion object {
        private val declared = CopyOnWriteArrayList<Upcall>()

        /** Every callback declared so far, which covers an owner once its class is initialised. */
        val all: List<Upcall> get() = declared.toList()
    }
}
