package dev.vibris.mod;

import dev.luna5ama.vibris.capture.GlArtifactCapture;
import dev.luna5ama.vibris.capture.TextureStatistics;
import dev.luna5ama.vibris.capture.GpuTextureAccumulator;
import dev.luna5ama.vibris.capture.TextureAccumulationOutput;
import dev.vibris.api.ArtifactSink;
import dev.vibris.api.CancellationToken;
import dev.vibris.api.TextureAnalysisRequest;
import dev.vibris.api.TextureAnalysisResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.IntSupplier;

/** All sampling and GPU resource lifetime operations run on the pipeline's render thread. */
final class TextureAnalysisJobs implements AutoCloseable {
	private final List<Pending> pending = new ArrayList<>();
	private volatile boolean closed;

	synchronized CompletionStage<TextureAnalysisResult> schedule(TextureAnalysisRequest request,
		ArtifactSink sink, CancellationToken cancellation, IntSupplier texture) {
		if (closed) return CompletableFuture.failedFuture(new IllegalStateException("Pipeline is closed"));
		Pending work = new Pending(request, sink, cancellation, texture);
		pending.add(work);
		return work.result;
	}

	synchronized void boundary(String passId, long frameId) {
		for (var iterator = pending.iterator(); iterator.hasNext();) {
			Pending work = iterator.next();
			if (work.result.isDone() || work.cancellation.isCancellationRequested()) {
				work.finishSampling();
				if (work.accumulator != null) work.accumulator.close();
				work.result.completeExceptionally(new CancellationException("Texture analysis cancelled"));
				iterator.remove();
				continue;
			}
			if (!Objects.equals(passId, work.request.passId())) continue;
			try {
				var selector = work.request.resource();
				if (work.request.accumulation() != null) {
					if (work.samplingStarted == 0) work.samplingStarted = System.nanoTime();
					if (work.accumulator == null) work.accumulator = new GpuTextureAccumulator(
						work.request.accumulation(), selector.region(), work.texture.getAsInt(), selector.mipLevel());
					CancellationToken token = () -> closed || work.result.isDone() || work.cancellation.isCancellationRequested();
					var queue = IrisVibrisLifecycle.READBACKS;
					if (!work.accumulator.sampleAsync(work.texture.getAsInt(), frameId, queue, token)) continue;
					work.finishSampling();
					long readStarted = System.nanoTime();
					var snapshot = TextureAccumulationOutput.snapshotAsync(work.request, work.accumulator, queue, token);
					work.accumulator.close();
					work.accumulator = null;
					finish(work, snapshot.thenApply(values -> {
						work.request.recordTiming("texture.readback", readStarted);
						return measure(work, "texture.statistics_and_artifact_write", () ->
							TextureAccumulationOutput.write(work.request, values, Objects.requireNonNull(work.sink), token));
					}));
				} else {
					long readStarted = System.nanoTime();
					finish(work, GlArtifactCapture.readTextureAsync(IrisVibrisLifecycle.READBACKS, work.texture.getAsInt(),
						selector.mipLevel(), selector.region(),
						() -> closed || work.result.isDone() || work.cancellation.isCancellationRequested(),
						readback -> {
							work.request.recordTiming("texture.readback", readStarted);
							return measure(work, "texture.statistics", () -> new TextureAnalysisResult(frameId,
								TextureStatistics.compute(readback.getMetadata().getChannelCount(),
									readback.values(selector.layer())), "{}", null));
						}));
				}
			} catch (Throwable failure) {
				work.finishSampling();
				work.result.completeExceptionally(failure);
			}
			iterator.remove();
			if (work.accumulator != null) work.accumulator.close();
		}
	}

	private static <T> T measure(Pending work, String operation, java.util.function.Supplier<T> block) {
		long start = System.nanoTime();
		try { return block.get(); }
		finally { work.request.recordTiming(operation, start); }
	}

	private static void finish(Pending work, CompletionStage<TextureAnalysisResult> pending) {
		pending.whenComplete((result, failure) -> {
			if (failure == null) work.result.complete(result);
			else work.result.completeExceptionally(failure);
		});
	}

	@Override public synchronized void close() {
		closed = true;
		pending.forEach(work -> {
			work.finishSampling();
			if (work.accumulator != null) work.accumulator.close();
			work.result.completeExceptionally(new CancellationException("Pipeline destroyed"));
		});
		pending.clear();
	}

	private static final class Pending {
		final TextureAnalysisRequest request;
		final ArtifactSink sink;
		final CancellationToken cancellation;
		final IntSupplier texture;
		final CompletableFuture<TextureAnalysisResult> result = new CompletableFuture<>();
		GpuTextureAccumulator accumulator;
		long samplingStarted;
		void finishSampling() {
			if (samplingStarted == 0) return;
			request.recordTiming("texture.sampling", samplingStarted);
			samplingStarted = 0;
		}
		Pending(TextureAnalysisRequest request, ArtifactSink sink, CancellationToken cancellation, IntSupplier texture) {
			this.request = request; this.sink = sink; this.cancellation = cancellation; this.texture = texture;
		}
	}
}
