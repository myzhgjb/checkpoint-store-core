package com.myzhgjb.checkpointstore.replay;

import com.myzhgjb.checkpointstore.checkpoint.Checkpoint;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 回放器：按检查点重放整条流程，并验证"同一步没有被执行两次"。
 *
 * <p>回放不是把业务再跑一遍（那会产生副作用），而是把检查点序列当作事实来源，
 * 校验 seq 单调、步骤不重复。重复执行次数 = 物理执行步数 - 已完成步骤数，
 * 恢复得好的 run 这个值必须为 0。</p>
 */
@Component
public class ReplayExecutor {

    public record ReplayResult(String runId,
                               List<String> replayedSteps,
                               int duplicates,
                               boolean monotonic,
                               String finalState) {
        public int replayedCount() {
            return replayedSteps.size();
        }
    }

    public ReplayResult replay(String runId, List<Checkpoint> checkpoints) {
        List<String> steps = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        boolean monotonic = true;
        long expect = 1;
        int duplicates = 0;

        for (Checkpoint cp : checkpoints) {
            if (cp.seq() != expect) {
                monotonic = false;
            }
            expect = cp.seq() + 1;
            // 同名步骤再次出现，说明同一动作被重复执行过（典型是没走检查点就重跑整个流程）
            if (!seen.add(cp.step())) {
                duplicates++;
            }
            steps.add(cp.step());
        }
        String finalState = checkpoints.isEmpty() ? "NONE" : checkpoints.get(checkpoints.size() - 1).state();
        return new ReplayResult(runId, steps, duplicates, monotonic, finalState);
    }
}
