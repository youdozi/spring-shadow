package local.shadow.boot;

import java.util.function.Supplier;

import local.shadow.Shadow.LocalContract;
import local.shadow.boot.RemoteProperties.Role;
import org.springframework.beans.factory.HierarchicalBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;

final class LocalShadowContract implements SmartInitializingSingleton, Supplier<LocalContract> {
    private final ShadowContract contract;
    private final ClassLoader loader;
    private final HierarchicalBeanFactory beans;
    private final ObjectProvider<ShadowStepAdvisor> advisor;
    private volatile LocalContract resolved;

    LocalShadowContract(ShadowContract contract, ClassLoader loader, HierarchicalBeanFactory beans,
                        ObjectProvider<ShadowStepAdvisor> advisor) {
        this.contract = contract;
        this.loader = loader;
        this.beans = beans;
        this.advisor = advisor;
    }

    boolean configured() {
        return contract != null;
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (configured()) {
            var recorder = contract.hasBindings() ? advisor.getObject().recorder() : null;
            resolved = new LocalContract(contract.operation(), contract.definition(Role.SOURCE, loader, recorder, beans),
                    contract.definition(Role.TARGET, loader, recorder, beans));
        }
    }

    @Override
    public LocalContract get() {
        return resolved;
    }
}
