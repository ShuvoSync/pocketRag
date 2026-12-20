package com.pocketrag.llm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn

class LlamaEngine {
    init {
        System.loadLibrary("pocketrag-llama")
    }

    private external fun nativeLoad(modelPath: String, nCtx: Int, nThreads: Int): Boolean
    private external fun nativeGenerate(prompt: String, maxTokens: Int, callback: TokenCallback)
    private external fun nativeStop()
    private external fun nativeUnload()

    fun interface TokenCallback {
        fun onToken(token: String)
    }

    fun loadModel(path: String, contextSize: Int = 2048, threads: Int = 4): Boolean =
        nativeLoad(path, contextSize, threads)

    fun generateStream(prompt: String, maxTokens: Int = 256): Flow<String> = callbackFlow {
        // nativeGenerate blocks until the whole answer is generated. Run it on
        // a worker so cancellation still reaches awaitClose { nativeStop() }.
        val worker = Thread {
            try {
                nativeGenerate(prompt, maxTokens) { token -> trySend(token) }
            } finally {
                close()
            }
        }
        worker.name = "pocketrag-llama-generate"
        worker.start()
        awaitClose {
            nativeStop()
            worker.join()
        }
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.Default)

    fun stop() = nativeStop()
    fun unload() = nativeUnload()
}
